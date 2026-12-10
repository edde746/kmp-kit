package com.edde746.desktop

import com.edde746.desktop.linux.FileChooserPortal
import com.edde746.desktop.linux.inFlatpak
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
 * included); the app's look and feel is left as it was. Inside a Flatpak the desktop portal's dialogs instead
 * ([FileChooserPortal]): a JFileChooser there sees only the sandbox, whose home folder is in memory and gone when the
 * app exits. Call each on the AWT event thread (Compose's main thread); each answers on it, after the event that asked
 * (a JFileChooser's modal loop runs in an AWT event of its own). None logs a path.
 *
 * @param portalParent a window as the portal names a dialog's parent: `x11:<its X window in hex>` for an X11 or
 *   Xwayland window, or "" for none (the dialog then shows on its own).
 */
class FileDialogs(private val portalParent: (Window) -> String) {
    /**
     * A folder picker over [parent], titled [title], opened at [initial] where that folder exists: [answered] gets the
     * picked folder, null when the user cancels; [failed] runs when the portal fails (logged).
     */
    fun chooseDirectory(parent: Window, title: String, initial: String?, answered: (File?) -> Unit, failed: () -> Unit = {}) {
        if (inFlatpak) {
            val window = portalParent(parent)
            return throughPortal({ FileChooserPortal.open(window, title, directory = true, folder = initial) }, failed, answered)
        }
        inOwnEvent {
            val chooser = inSystemLook { JFileChooser() }
            chooser.dialogTitle = title
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            chooser.isAcceptAllFileFilterUsed = false
            initial?.let(::File)?.takeIf { it.isDirectory }?.let { folder ->
                chooser.currentDirectory = folder.parentFile ?: folder
                chooser.selectedFile = folder
            }
            answered(if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null)
        }
    }

    /**
     * A save dialog over [parent], [fileName] proposed: [answered] gets the file to write, null when the user cancels;
     * [failed] runs when the portal fails (logged). The chooser starts in its default folder (Documents on Windows,
     * the home folder on Linux) and, with a [type], lists that type's files and gives a name typed there without an
     * extension the type's; the portal's dialog starts where the desktop chooses, and its file is the one the user
     * named (the only one the document portal shares).
     */
    fun chooseSaveFile(parent: Window, fileName: String, type: FileType?, answered: (File?) -> Unit, failed: () -> Unit) {
        if (inFlatpak) {
            val window = portalParent(parent)
            val title = UIManager.getString("FileChooser.saveDialogTitleText").orEmpty()
            return throughPortal({ FileChooserPortal.save(window, title, fileName) }, failed, answered)
        }
        inOwnEvent {
            val chooser = inSystemLook { JFileChooser() }
            type?.let { chooser.fileFilter = FileNameExtensionFilter(it.description, it.extension) }
            chooser.selectedFile = File(chooser.currentDirectory, fileName)
            if (chooser.showSaveDialog(parent) != JFileChooser.APPROVE_OPTION) {
                answered(null)
            } else {
                val chosen = chooser.selectedFile
                answered(if (type != null && chosen.extension.isEmpty()) File(chosen.path + "." + type.extension) else chosen)
            }
        }
    }

    /**
     * An open dialog over [parent], every file listed (one saved under another type is still offered): [answered] gets
     * the chosen file, null when the user cancels; [failed] runs when the portal fails (logged).
     */
    fun chooseOpenFile(parent: Window, answered: (File?) -> Unit, failed: () -> Unit) {
        if (inFlatpak) {
            val window = portalParent(parent)
            val title = UIManager.getString("FileChooser.openDialogTitleText").orEmpty()
            return throughPortal({ FileChooserPortal.open(window, title, directory = false, folder = null) }, failed, answered)
        }
        inOwnEvent {
            val chooser = inSystemLook { JFileChooser() }
            answered(if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null)
        }
    }

    /**
     * Runs [show], a modal dialog, in an AWT event of its own, after the caller's event. Entered from a coroutine
     * Compose's UI dispatcher is flushing, the dialog's nested event loop draws frames that flush that dispatcher again,
     * which throws (CoroutinesInternalError, then ConcurrentModificationException) and leaves the window unresponsive.
     */
    private fun inOwnEvent(show: () -> Unit) = EventQueue.invokeLater(show)

    /**
     * Runs the portal's dialog [show] on a thread of its own (it blocks until the user answers): what the user chose
     * (null when cancelled) goes to [answered], or [failed] runs when the portal couldn't show it (logged), on the AWT
     * event thread.
     */
    private fun throughPortal(show: () -> File?, failed: () -> Unit, answered: (File?) -> Unit) {
        thread(name = "Files.portal", isDaemon = true) {
            val result = try {
                Result.success(show())
            } catch (e: IOException) {
                Log.w(TAG) { "The file dialog couldn't be shown: ${e.message}" }
                Result.failure(e)
            }
            EventQueue.invokeLater { result.fold(answered) { failed() } }
        }
    }

    /** [create]'s components get the system's look and feel; the one in effect before is restored afterwards. */
    private fun <T> inSystemLook(create: () -> T): T {
        val previous = UIManager.getLookAndFeel()
        val switched = runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }.isSuccess
        try {
            return create()
        } finally {
            if (switched && previous != null) runCatching { UIManager.setLookAndFeel(previous) }
        }
    }

    private companion object {
        const val TAG = "Files"
    }
}

/** A file type a save dialog lists, and the [extension] (without its dot) a name typed without one gets. */
data class FileType(val description: String, val extension: String)
