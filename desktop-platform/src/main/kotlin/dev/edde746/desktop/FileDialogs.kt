package dev.edde746.desktop

import dev.edde746.desktop.linux.FileChooserPortal
import dev.edde746.desktop.linux.XdgForeign
import dev.edde746.desktop.linux.requireDBusJava
import dev.edde746.desktop.windows.WindowsFileDialog
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The system's file dialogs over one window ([parent]), each modal over it:
 * - on Windows the common item dialog (`IFileOpenDialog`, `IFileSaveDialog`) owned by the window's HWND, which it
 *   disables while it shows;
 * - on Linux (Wayland) the desktop portal's file chooser (xdg-desktop-portal's `org.freedesktop.portal.FileChooser` on
 *   the D-Bus session bus; [FileChooserPortal]), inside a Flatpak and outside it alike, parented to the window through
 *   its xdg-foreign handle (`wayland:<handle>`, [XdgForeign]: one exporter on the window's Wayland connection for all
 *   of its dialogs). A compositor without xdg-foreign shows it on its own. Inside a Flatpak the portal shares the
 *   chosen file with the sandbox.
 *
 * They choose a file or folder, nothing more: reading and writing it (a size limit, its encoding, its failures) is the
 * app's.
 *
 * Call each from any thread; it returns at once, and the dialog runs on a thread of its own until the user answers.
 * One dialog at a time per window, whichever [FileDialogs] asks for it: a call while another is open over the same
 * window fails with [DialogAlreadyOpenException]. Each call is answered once, through [answers] (the app's UI thread:
 * compose-dcomp's `runOnUiThread`): `answered` with the choice or null when the user cancelled, or `failed` with the
 * cause when no dialog could answer (Windows refused the dialog; the portal failed or is out of reach: no session bus,
 * no portal, no dbus-java, the `linux` feature variant). None logs a path; failures go to [log] too.
 *
 * [close] before the window goes (before its Wayland connection closes, before its HWND is destroyed): it releases
 * the window's exporter and ends the dialog that is open (cancelled without waiting for it; its call, unless answered
 * already, fails), and every answer is handed to [answers] by the time it returns. The window stays taken until the
 * dialog is gone. A call after [close] throws [IllegalStateException]. [answers] queues each task and returns, never
 * blocking on a submission (compose-dcomp's `runOnUiThread` posts to the UI thread, or runs at once on it), and runs
 * every task handed to it until [close] has returned.
 */
public class FileDialogs(
    private val parent: DialogParent,
    private val answers: Executor,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : AutoCloseable {
    private val lock = Any()

    /** The dialog open over [parent] through this instance; null while none is. Guarded by [lock]. */
    private var open: Request? = null

    /** The dialog open over [parent] through this instance; null while none is. */
    internal val openRequest: Request? get() = synchronized(lock) { open }

    /** [close] has begun. Guarded by [lock]. */
    private var closed = false

    /** The window's xdg-foreign exporter, under Wayland. */
    private val foreign = (parent as? DialogParent.Wayland)?.let { XdgForeign(it.display, log) }

    /**
     * A folder picker titled [title], opened at [initial] where that folder exists: [answered] gets the picked folder,
     * null when the user cancels.
     */
    public fun chooseDirectory(title: String, initial: String?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        ask(answered, failed) { request ->
            val folder = initial?.takeIf { File(it).isDirectory }
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseFolder(parent.hwnd, title, folder, request)
                is DialogParent.Wayland -> throughPortal(parent, request) { window, cancelled ->
                    FileChooserPortal.open(window, title, directory = true, folder = folder, cancelled = cancelled)
                }
            }
        }
    }

    /**
     * A save dialog titled [title], [fileName] proposed: [answered] gets the file to write, null when the user cancels.
     * With a [type] the dialog lists that type's files, of any case. The file is exactly the one the dialog answered,
     * which asked before replacing it; whether its name gets an extension is the system dialog's own: Windows' adds the
     * type's first to a name typed without one; KDE's adds it to a name that doesn't end with it, unless the user opts
     * out (FileChooserPortal's filter); GTK's (GNOME's portal, the GTK portal) never adds one, so there a name typed
     * without one stays without it, as in GTK's own apps. The dialog starts where the system chooses.
     */
    public fun chooseSaveFile(title: String, fileName: String, type: FileType?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        ask(answered, failed) { request ->
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseSave(parent.hwnd, title, fileName, type, request)
                is DialogParent.Wayland -> throughPortal(parent, request) { window, cancelled ->
                    FileChooserPortal.save(window, title, fileName, type, cancelled)
                }
            }
        }
    }

    /**
     * An open dialog titled [title]: [answered] gets the chosen file, null when the user cancels. With a [type] it lists
     * that type's files; without one, every file.
     */
    public fun chooseOpenFile(title: String, type: FileType?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        ask(answered, failed) { request ->
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseOpen(parent.hwnd, title, type, request)
                is DialogParent.Wayland -> throughPortal(parent, request) { window, cancelled ->
                    FileChooserPortal.open(window, title, directory = false, folder = null, type = type, cancelled = cancelled)
                }
            }
        }
    }

    /**
     * Ends the open dialog: claims its answer unless the dialog's thread has already, cancels the dialog without waiting
     * for it, releases the window's xdg-foreign exporter, and then fails the claimed call through [answers]; an answer
     * the dialog's thread claimed is handed over by the time this returns. The window stays taken until the dialog has
     * gone. Call it before the window's native window goes. A second call does nothing.
     */
    override fun close() {
        val request = synchronized(lock) {
            if (closed) return
            closed = true
            open
        }
        val claimed = request != null && request.claim()
        request?.cancel()
        foreign?.close()
        if (request == null) return
        if (claimed) answers.execute { request.failed(IOException("the window's file dialogs were closed")) } else request.handedOver.join()
    }

    /** The portal's dialog [show], given the window's `wayland:` handle ("" without an exporter) and its cancellation. */
    private fun throughPortal(parent: DialogParent.Wayland, request: Request, show: (String, CompletableFuture<Unit>) -> File?): File? {
        requireDBusJava("The file chooser portal")
        val cancelled = CompletableFuture<Unit>()
        request.whenCancelled { cancelled.complete(Unit) }
        val export = checkNotNull(foreign).export(parent.surface)
        try {
            return show(export?.let { "wayland:${it.handle}" }.orEmpty(), cancelled)
        } finally {
            export?.let(foreign::unexport)
        }
    }

    /**
     * Takes [parent] for one dialog and runs [show], a dialog that blocks until the user answers, on a thread of its
     * own: what the user chose (null when cancelled) goes to [answered], or [failed] gets why no dialog could answer,
     * through [answers]; unless [close] claimed the call first. A dialog out of reach (dbus-java missing: a class that
     * fails to load) is a failure too, never a call left unanswered. A window with a dialog open already fails at once
     * ([DialogAlreadyOpenException]). The window is free again once that thread is done.
     */
    internal fun ask(answered: (File?) -> Unit, failed: (IOException) -> Unit, show: (Request) -> File?) {
        val request = Request(answered, failed)
        val taken = synchronized(lock) {
            check(!closed) { "the file dialogs of this window were closed" }
            busy.add(parent).also { if (it) open = request }
        }
        if (!taken) {
            answers.execute { failed(DialogAlreadyOpenException()) }
            return
        }
        thread(name = "Files.dialog", isDaemon = true) {
            try {
                val result = try {
                    Result.success(show(request))
                } catch (e: IOException) {
                    Result.failure(e)
                } catch (e: RuntimeException) {
                    Result.failure(IOException("the file dialog failed", e))
                } catch (e: LinkageError) {
                    Result.failure(IOException("the file dialog is out of reach", e))
                }
                if (request.claim()) {
                    try {
                        result.exceptionOrNull()?.let { log.w(TAG, it.cause) { "The file dialog couldn't answer: ${it.message}" } }
                        answers.execute { result.fold(request.answered) { request.failed(it as IOException) } }
                    } finally {
                        request.handedOver.complete(Unit)
                    }
                }
            } finally {
                synchronized(lock) {
                    open = null
                    busy.remove(parent)
                }
                request.ended.complete(Unit)
            }
        }
    }

    /** One call's dialog: its answers, claimed once, and its cancellation by [close]. */
    internal class Request(val answered: (File?) -> Unit, val failed: (IOException) -> Unit) {
        /** On Windows, the dialog's window once the dialog has opened its first folder and takes input. */
        val shown = CompletableFuture<Long>()

        /** Completes as the dialog's thread is done and the window free again. */
        val ended = CompletableFuture<Unit>()

        /** Completes once the dialog's thread, having claimed the answer, has handed it to the app's executor. */
        val handedOver = CompletableFuture<Unit>()

        private val claimed = AtomicBoolean()

        // Guarded by this.
        private var cancelled = false
        private var onCancel: (() -> Unit)? = null

        /** Claims the call's answer: true for the first of the dialog's thread and [close] to ask, which answers. */
        fun claim(): Boolean = claimed.compareAndSet(false, true)

        /**
         * Runs [action] once the request is cancelled: at once if it is already, else on [cancel]'s thread. The
         * dialog's thread names how it ends its dialog, once it can.
         */
        fun whenCancelled(action: () -> Unit) {
            val now = synchronized(this) {
                if (!cancelled) onCancel = action
                cancelled
            }
            if (now) action()
        }

        fun cancel() {
            val action = synchronized(this) {
                cancelled = true
                onCancel.also { onCancel = null }
            }
            action?.invoke()
        }
    }

    private companion object {
        const val TAG = "Files"

        /** The windows with a dialog open, across every [FileDialogs]. */
        val busy: MutableSet<DialogParent> = ConcurrentHashMap.newKeySet()
    }
}

/** A file dialog was asked for over a window that has one open already: the open one stays, and this one isn't shown. */
public class DialogAlreadyOpenException : IOException("a file dialog is open over this window already")

/**
 * The window a file dialog belongs to, by its native handles (compose-dcomp's `DirectCompositionWindowScope`: `hwnd` on
 * Windows; `nativeDisplayHandle` and `nativeSurfaceHandle` under Wayland).
 */
public sealed interface DialogParent {
    /** A Win32 top-level window: its `HWND`. */
    public data class Win32(val hwnd: Long) : DialogParent

    /** A Wayland `xdg_toplevel`'s surface: its connection's `wl_display*` and the `wl_surface*`. */
    public data class Wayland(val display: Long, val surface: Long) : DialogParent
}

/**
 * A file type a dialog lists: its [description] and the [extensions] (without their dots, compared without regard to
 * case) its files have. A save dialog may add the first, [extension], to the name the user types
 * ([FileDialogs.chooseSaveFile]).
 */
public data class FileType(val description: String, val extensions: List<String>) {
    /** A type of one [extension]. */
    public constructor(description: String, extension: String) : this(description, listOf(extension))

    init {
        require(extensions.isNotEmpty() && extensions.none { it.isEmpty() || it.startsWith('.') }) {
            "a file type has extensions, each without its dot: $extensions"
        }
    }

    /** The first of [extensions]: the one a save dialog may add to the name the user types. */
    public val extension: String get() = extensions.first()
}
