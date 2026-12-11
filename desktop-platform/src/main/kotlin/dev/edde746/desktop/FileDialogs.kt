package dev.edde746.desktop

import dev.edde746.desktop.linux.FileChooserPortal
import dev.edde746.desktop.linux.Flatpak
import dev.edde746.desktop.linux.requireDBusJava
import java.awt.EventQueue
import java.awt.Window
import java.io.File
import java.io.IOException
import javax.swing.JFileChooser
import javax.swing.UIManager
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.concurrent.thread

/**
 * The desktop's file dialogs: a modal JFileChooser over the window, built in the system's look as the JDK names it
 * (Windows' file dialog style on Windows, GTK's on GNOME, and Swing's own Metal look on any other Linux desktop, KDE
 * included). Inside a Flatpak the desktop portal's dialogs instead ([FileChooserPortal]): a JFileChooser there sees
 * only the sandbox, whose home folder is in memory and gone when the app exits.
 *
 * They choose a file or folder, nothing more: reading and writing it (a size limit, its encoding, its failures) is the
 * app's.
 *
 * Call each on the AWT event thread (Compose's main thread); each answers there once, after the event that asked (a
 * JFileChooser's modal loop runs in an AWT event of its own): `answered` with the choice or null when the user
 * cancelled, or `failed` with the cause when no dialog could answer (the portal failed or is out of reach: no dbus-java,
 * the `linux` feature variant, or no parent window without [DesktopWindow]'s JVM flags; or the chooser couldn't be made
 * or ended without an answer). None logs a path; failures go to [log] too.
 *
 * A JFileChooser takes the look and feel in effect as it is made: the system's is set around its construction and the
 * app's put back right after, on the event thread; a failure of either is logged and the chooser keeps the look it
 * got.
 *
 * @param portalParent a window as the portal names a dialog's parent: `x11:<its X window in hex>` for an X11 or
 *   Xwayland window, or "" for none (the dialog then shows on its own); [DesktopWindow.portalParent] by default.
 */
public class FileDialogs(
    private val portalParent: (Window) -> String = DesktopWindow::portalParent,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) {
    /**
     * A folder picker over [parent], titled [title], opened at [initial] where that folder exists: [answered] gets the
     * picked folder, null when the user cancels.
     */
    public fun chooseDirectory(parent: Window, title: String, initial: String?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        if (Flatpak.sandboxed) {
            return throughPortal({ portalParent(parent) }, answered, failed) { window ->
                FileChooserPortal.open(window, title, directory = true, folder = initial)
            }
        }
        inOwnEvent(answered, failed) {
            val chooser = inSystemLook { JFileChooser() }
            chooser.dialogTitle = title
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            chooser.isAcceptAllFileFilterUsed = false
            initial?.let(::File)?.takeIf { it.isDirectory }?.let { folder ->
                chooser.currentDirectory = folder.parentFile ?: folder
                chooser.selectedFile = folder
            }
            chosen(chooser.showOpenDialog(parent)) { chooser.selectedFile }
        }
    }

    /**
     * A save dialog over [parent], [fileName] proposed: [answered] gets the file to write, null when the user cancels.
     * With a [type] both choosers list that type's files. The Swing chooser starts in its default folder (Documents on
     * Windows, the home folder on Linux) and gives a name typed there without an extension the type's first; the
     * portal's dialog starts where the desktop chooses, and its file is the one the user named (the only one the
     * document portal shares).
     */
    public fun chooseSaveFile(parent: Window, fileName: String, type: FileType?, answered: (File?) -> Unit, failed: (IOException) -> Unit) {
        if (Flatpak.sandboxed) {
            val title = UIManager.getString("FileChooser.saveDialogTitleText").orEmpty()
            return throughPortal({ portalParent(parent) }, answered, failed) { window -> FileChooserPortal.save(window, title, fileName, type) }
        }
        inOwnEvent(answered, failed) {
            val chooser = inSystemLook { JFileChooser() }
            type?.let { chooser.fileFilter = it.swingFilter() }
            chooser.selectedFile = File(chooser.currentDirectory, fileName)
            chosen(chooser.showSaveDialog(parent)) {
                val file = chooser.selectedFile
                if (type != null && file.extension.isEmpty()) File(file.path + "." + type.extension) else file
            }
        }
    }

    /**
     * An open dialog over [parent]: [answered] gets the chosen file, null when the user cancels. With a [type] it lists
     * that type's files first (the user may still switch to all files); without one, every file.
     */
    public fun chooseOpenFile(parent: Window, answered: (File?) -> Unit, failed: (IOException) -> Unit, type: FileType? = null) {
        if (Flatpak.sandboxed) {
            val title = UIManager.getString("FileChooser.openDialogTitleText").orEmpty()
            return throughPortal({ portalParent(parent) }, answered, failed) { window ->
                FileChooserPortal.open(window, title, directory = false, folder = null, type = type)
            }
        }
        inOwnEvent(answered, failed) {
            val chooser = inSystemLook { JFileChooser() }
            type?.let { chooser.fileFilter = it.swingFilter() }
            chosen(chooser.showOpenDialog(parent)) { chooser.selectedFile }
        }
    }

    private fun FileType.swingFilter() = FileNameExtensionFilter(description, *extensions.toTypedArray())

    /** What a JFileChooser's [result] means: the [file] approved, null cancelled; ERROR_OPTION ended it unanswered. */
    private fun chosen(result: Int, file: () -> File): File? = when (result) {
        JFileChooser.APPROVE_OPTION -> file()
        JFileChooser.CANCEL_OPTION -> null
        else -> throw IOException("the file dialog ended without an answer")
    }

    /**
     * Runs [show], a modal dialog, in an AWT event of its own, after the caller's event: its choice goes to [answered],
     * or what it threw to [failed]. Entered from a coroutine Compose's UI dispatcher is flushing, the dialog's nested
     * event loop draws frames that flush that dispatcher again, which throws (CoroutinesInternalError, then
     * ConcurrentModificationException) and leaves the window unresponsive.
     */
    private fun inOwnEvent(answered: (File?) -> Unit, failed: (IOException) -> Unit, show: () -> File?) = EventQueue.invokeLater {
        val chosen = try {
            show()
        } catch (e: IOException) {
            return@invokeLater fail(e, failed)
        } catch (e: RuntimeException) {
            return@invokeLater fail(IOException("the file dialog couldn't be shown", e), failed)
        }
        answered(chosen)
    }

    /**
     * Runs the portal's dialog [show] over the parent [window] names on a thread of its own (it blocks until the user
     * answers): what the user chose (null when cancelled) goes to [answered], or [failed] gets why the portal couldn't
     * show it, on the AWT event thread. Without dbus-java, or a parent window AWT's internals won't give (a missing JVM
     * flag), the portal is out of reach: a failure too, never a call left unanswered.
     */
    internal fun throughPortal(window: () -> String, answered: (File?) -> Unit, failed: (IOException) -> Unit, show: (String) -> File?) {
        thread(name = "Files.portal", isDaemon = true) {
            val result = try {
                // Before the portal's classes load: they name dbus-java's and fail to load without it.
                requireDBusJava("The file chooser portal")
                Result.success(show(window()))
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: RuntimeException) {
                Result.failure(IOException("the file chooser portal failed", e))
            } catch (e: LinkageError) {
                Result.failure(IOException("the file chooser portal is out of reach", e))
            }
            EventQueue.invokeLater { result.fold(answered) { fail(it as IOException, failed) } }
        }
    }

    private fun fail(e: IOException, failed: (IOException) -> Unit) {
        log.w(TAG, e.cause) { "The file dialog couldn't answer: ${e.message}" }
        failed(e)
    }

    /** [create]'s components get the system's look and feel; the one in effect before is put back afterwards. */
    private fun <T> inSystemLook(create: () -> T): T {
        val previous = UIManager.getLookAndFeel()
        val switched = try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
            true
        } catch (e: Exception) {
            log.w(TAG, e) { "the system's look and feel couldn't be set: the file dialog has the app's" }
            false
        }
        try {
            return create()
        } finally {
            if (switched && previous != null) {
                try {
                    UIManager.setLookAndFeel(previous)
                } catch (e: Exception) {
                    log.w(TAG, e) { "the app's look and feel couldn't be put back: the system's stays in effect" }
                }
            }
        }
    }

    private companion object {
        const val TAG = "Files"
    }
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
