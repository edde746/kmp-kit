package dev.edde746.desktop

import dev.edde746.desktop.linux.FileChooserPortal
import dev.edde746.desktop.linux.XdgForeign
import dev.edde746.desktop.linux.requireDBusJava
import dev.edde746.desktop.windows.WindowsFileDialog
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/**
 * The desktop's file dialogs, the system's own, each modal over the app's window ([DialogParent]):
 * - on Windows the common item dialog (`IFileOpenDialog`, `IFileSaveDialog`) owned by the window's HWND, which it
 *   disables while it shows;
 * - on Linux (Wayland) the desktop portal's file chooser (xdg-desktop-portal's `org.freedesktop.portal.FileChooser` on
 *   the D-Bus session bus; [FileChooserPortal]), inside a Flatpak and outside it alike, parented to the window through
 *   its xdg-foreign handle (`wayland:<handle>`, [XdgForeign]). A compositor without xdg-foreign shows it on its own.
 *   Inside a Flatpak the portal shares the chosen file with the sandbox.
 *
 * They choose a file or folder, nothing more: reading and writing it (a size limit, its encoding, its failures) is the
 * app's.
 *
 * Call each from any thread; it returns at once, and the dialog runs on a thread of its own until the user answers.
 * The answer comes once, through [answers] (the app's UI thread: compose-dcomp's `runOnUiThread`): `answered` with the
 * choice or null when the user cancelled, or `failed` with the cause when no dialog could answer (Windows refused the
 * dialog; the portal failed or is out of reach: no session bus, no portal, no dbus-java, the `linux` feature variant).
 * None logs a path; failures go to [log] too.
 */
public class FileDialogs(
    private val answers: Executor,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) {
    /**
     * A folder picker over [parent], titled [title], opened at [initial] where that folder exists: [answered] gets the
     * picked folder, null when the user cancels.
     */
    public fun chooseDirectory(parent: DialogParent, title: String, initial: String?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        val folder = initial?.takeIf { File(it).isDirectory }
        onOwnThread(answered, failed) {
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseFolder(parent.hwnd, title, folder)
                is DialogParent.Wayland -> throughPortal(parent) { window -> FileChooserPortal.open(window, title, directory = true, folder = folder) }
            }
        }
    }

    /**
     * A save dialog over [parent], titled [title], [fileName] proposed: [answered] gets the file to write, null when the
     * user cancels. With a [type] the dialog lists that type's files; Windows gives a name typed without an extension
     * the type's first and asks before replacing a file, and the portal's file is exactly the one the user named (the
     * only one the document portal shares). The dialog starts where the system chooses.
     */
    public fun chooseSaveFile(parent: DialogParent, title: String, fileName: String, type: FileType?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        onOwnThread(answered, failed) {
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseSave(parent.hwnd, title, fileName, type)
                is DialogParent.Wayland -> throughPortal(parent) { window -> FileChooserPortal.save(window, title, fileName, type) }
            }
        }
    }

    /**
     * An open dialog over [parent], titled [title]: [answered] gets the chosen file, null when the user cancels. With a
     * [type] it lists that type's files; without one, every file.
     */
    public fun chooseOpenFile(parent: DialogParent, title: String, type: FileType?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        onOwnThread(answered, failed) {
            when (parent) {
                is DialogParent.Win32 -> WindowsFileDialog.chooseOpen(parent.hwnd, title, type)
                is DialogParent.Wayland -> throughPortal(parent) { window -> FileChooserPortal.open(window, title, directory = false, folder = null, type = type) }
            }
        }
    }

    /** The portal's dialog [show], given [parent] as the portal names it (dbus-java checked before its classes load). */
    private fun throughPortal(parent: DialogParent.Wayland, show: (String) -> File?): File? {
        requireDBusJava("The file chooser portal")
        return XdgForeign.withHandle(parent.display, parent.surface, log) { handle -> show(handle?.let { "wayland:$it" }.orEmpty()) }
    }

    /**
     * Runs [show], a dialog that blocks until the user answers, on a thread of its own: what the user chose (null when
     * cancelled) goes to [answered], or [failed] gets why no dialog could answer, through [answers]. A dialog out of reach
     * (dbus-java missing: a class that fails to load) is a failure too, never a call left unanswered.
     */
    internal fun onOwnThread(answered: (File?) -> Unit, failed: (IOException) -> Unit, show: () -> File?) {
        thread(name = "Files.dialog", isDaemon = true) {
            val result = try {
                Result.success(show())
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: RuntimeException) {
                Result.failure(IOException("the file dialog failed", e))
            } catch (e: LinkageError) {
                Result.failure(IOException("the file dialog is out of reach", e))
            }
            result.exceptionOrNull()?.let { log.w(TAG, it.cause) { "The file dialog couldn't answer: ${it.message}" } }
            answers.execute { result.fold(answered) { failed(it as IOException) } }
        }
    }

    private companion object {
        const val TAG = "Files"
    }
}

/**
 * The window a file dialog belongs to, by its native handles (compose-dcomp's `DirectCompositionWindowScope`: `hwnd` on
 * Windows; `nativeDisplayHandle` and `nativeSurfaceHandle` under Wayland). The window stays open while its dialog shows.
 */
public sealed interface DialogParent {
    /** A Win32 top-level window: its `HWND`. */
    public data class Win32(val hwnd: Long) : DialogParent

    /** A Wayland `xdg_toplevel`'s surface: its connection's `wl_display*` and the `wl_surface*`. */
    public data class Wayland(val display: Long, val surface: Long) : DialogParent
}

/**
 * A file type a dialog lists: its [description] and the [extensions] (without their dots, compared without regard to
 * case) its files have. A save dialog gives a name typed without an extension the first, [extension].
 */
public data class FileType(val description: String, val extensions: List<String>) {
    /** A type of one [extension]. */
    public constructor(description: String, extension: String) : this(description, listOf(extension))

    init {
        require(extensions.isNotEmpty() && extensions.none { it.isEmpty() || it.startsWith('.') }) {
            "a file type has extensions, each without its dot: $extensions"
        }
    }

    /** The first of [extensions]: the one a save dialog gives a name typed without one. */
    public val extension: String get() = extensions.first()
}
