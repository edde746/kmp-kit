package dev.edde746.desktop.windows

import dev.edde746.desktop.FileDialogs
import dev.edde746.desktop.FileType
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.wide
import dev.edde746.desktop.wideString
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/**
 * Windows' common item dialog ([dev.edde746.desktop.FileDialogs] on Windows) through COM over FFM ([WinRt.call]):
 * `IFileDialog` from the open or save dialog's class, shown modal over the owner window (`IModalWindow::Show`, which
 * disables the owner until it closes), file system items only. A dialog opens at the folder the app last used, else in
 * the user's Documents (its default folder) rather than the process's working directory. Each call runs on the calling
 * thread, in a single-threaded apartment of its own for its length, and blocks until the user answers: call it off the
 * owner's thread, which keeps pumping its messages meanwhile.
 *
 * The dialog tells its [FileDialogs.Request] once it has opened its first folder (`IFileDialogEvents::OnFolderChange`):
 * the request's `shown` gets the dialog's window. A cancellation of the request presses the live dialog's Cancel, or
 * keeps the dialog from showing at all when it comes first.
 */
internal object WindowsFileDialog {
    private val CLSID_FILE_OPEN_DIALOG = WinRt.guid("dc1c5a9c-e88a-4dde-a5a1-60f82a20aef7")
    private val CLSID_FILE_SAVE_DIALOG = WinRt.guid("c0b4e2f3-ba21-4773-8dba-335ec946eb8b")
    private val IID_IFILE_DIALOG = WinRt.guid("42f85136-db7e-439c-85f1-e4075d135fc8")
    private val IID_ISHELL_ITEM = WinRt.guid("43826d1e-e718-42ee-bc55-a1e261c37bfe")
    private val IID_IOLE_WINDOW = WinRt.guid("00000114-0000-0000-c000-000000000046")

    // IFileDialog's vtable: IUnknown 0-2, IModalWindow::Show 3, then its own methods in order.
    private const val SHOW = 3
    private const val SET_FILE_TYPES = 4
    private const val ADVISE = 7
    private const val UNADVISE = 8
    private const val SET_OPTIONS = 9
    private const val GET_OPTIONS = 10
    private const val SET_DEFAULT_FOLDER = 11
    private const val SET_FOLDER = 12
    private const val SET_FILE_NAME = 15
    private const val SET_TITLE = 17
    private const val GET_RESULT = 20
    private const val SET_DEFAULT_EXTENSION = 22

    /** IShellItem::GetDisplayName. */
    private const val GET_DISPLAY_NAME = 5
    private const val SIGDN_FILESYSPATH = 0x80058000.toInt()

    /** IOleWindow::GetWindow. */
    private const val GET_WINDOW = 3
    private const val WM_COMMAND = 0x0111
    private const val IDCANCEL = 2L

    private const val FOS_PICKFOLDERS = 0x20
    private const val FOS_FORCEFILESYSTEM = 0x40
    private const val COINIT_APARTMENTTHREADED = 0x2
    private const val COINIT_DISABLE_OLE1DDE = 0x4
    private const val CLSCTX_INPROC_SERVER = 0x1

    /** `HRESULT_FROM_WIN32(ERROR_CANCELLED)`: Show's answer when the user cancels. */
    private const val CANCELLED = 0x800704C7.toInt()

    /** The folder picker, opened at [folder] (an existing folder) when given. */
    fun chooseFolder(owner: Long, title: String, folder: File?, request: FileDialogs.Request): File? =
        show(owner, CLSID_FILE_OPEN_DIALOG, FOS_PICKFOLDERS, request) { dialog, a ->
            setTitle(dialog, a, title)
            // The shell names absolute paths without `.` and `..` only.
            folder?.let { setFolder("SetFolder", dialog, SET_FOLDER, a, it.absoluteFile.normalize().path) }
        }

    /** The open dialog, listing [type]'s files when given. */
    fun chooseOpen(owner: Long, title: String, type: FileType?, request: FileDialogs.Request): File? =
        show(owner, CLSID_FILE_OPEN_DIALOG, 0, request) { dialog, a ->
            setTitle(dialog, a, title)
            type?.let { setFileType(dialog, a, it) }
        }

    /** The save dialog, [fileName] proposed; with a [type] it lists that type's files and adds its extension to a name typed without one. */
    fun chooseSave(owner: Long, title: String, fileName: String, type: FileType?, request: FileDialogs.Request): File? =
        show(owner, CLSID_FILE_SAVE_DIALOG, 0, request) { dialog, a ->
            setTitle(dialog, a, title)
            WinRt.invoke("IFileDialog::SetFileName", dialog, SET_FILE_NAME, a.wide(fileName))
            type?.let {
                setFileType(dialog, a, it)
                WinRt.invoke("IFileDialog::SetDefaultExtension", dialog, SET_DEFAULT_EXTENSION, a.wide(it.extension))
            }
        }

    /**
     * Makes the dialog of [clsid] with its default options plus [options], sets it up ([setUp]), shows it over [owner]
     * and answers the chosen item's path; null when the user (or [request]'s cancellation) cancelled.
     */
    private fun show(owner: Long, clsid: MemorySegment, options: Int, request: FileDialogs.Request, setUp: (MemorySegment, Arena) -> Unit): File? {
        val initialized = Api.coInitializeEx.int(MemorySegment.NULL, COINIT_APARTMENTTHREADED or COINIT_DISABLE_OLE1DDE)
        if (initialized < 0) throw IOException("the file dialog failed", ComException("CoInitializeEx", initialized))
        try {
            return Arena.ofConfined().use { a ->
                val out = a.allocate(ADDRESS)
                WinRt.check("CoCreateInstance(FileDialog)", Api.coCreateInstance.int(clsid, MemorySegment.NULL, CLSCTX_INPROC_SERVER, IID_IFILE_DIALOG, out))
                val dialog = out.get(ADDRESS, 0)
                val events = Events(request)
                try {
                    val defaults = WinRt.invokeForInt("IFileDialog::GetOptions", dialog, GET_OPTIONS)
                    WinRt.invoke("IFileDialog::SetOptions", dialog, SET_OPTIONS, defaults or options or FOS_FORCEFILESYSTEM)
                    WindowsKnownFolders.documents()?.let { setFolder("SetDefaultFolder", dialog, SET_DEFAULT_FOLDER, a, it.toString()) }
                    setUp(dialog, a)
                    val cookie = WinRt.invokeForInt("IFileDialog::Advise", dialog, ADVISE, events.pointer)
                    val shown = try {
                        // Cancelled before the dialog is up (the window closing): no dialog, over a window that may be gone.
                        if (events.isCancelled) return@use null
                        WinRt.call(dialog, SHOW, MemorySegment.ofAddress(owner))
                    } finally {
                        events.disarm()
                        WinRt.call(dialog, UNADVISE, cookie)
                    }
                    if (shown == CANCELLED) return@use null
                    WinRt.check("IFileDialog::Show", shown)
                    val item = WinRt.invokeForObject("IFileDialog::GetResult", dialog, GET_RESULT)
                    try {
                        path(item)
                    } finally {
                        WinRt.release(item)
                    }
                } finally {
                    WinRt.release(dialog)
                    events.release()
                }
            }
        } catch (e: ComException) {
            throw IOException("the file dialog failed: ${e.message}", e)
        } finally {
            Api.coUninitialize.invokeWithArguments()
        }
    }

    private fun setTitle(dialog: MemorySegment, a: Arena, title: String) {
        if (title.isNotEmpty()) WinRt.invoke("IFileDialog::SetTitle", dialog, SET_TITLE, a.wide(title))
    }

    /** [type] as the dialog's one filter (`COMDLG_FILTERSPEC`: its name and `*.a;*.b`). */
    private fun setFileType(dialog: MemorySegment, a: Arena, type: FileType) {
        val spec = a.allocate(ADDRESS.byteSize() * 2)
        spec.set(ADDRESS, 0, a.wide(type.description))
        spec.set(ADDRESS, ADDRESS.byteSize(), a.wide(type.extensions.joinToString(";") { "*.$it" }))
        WinRt.invoke("IFileDialog::SetFileTypes", dialog, SET_FILE_TYPES, 1, spec)
    }

    /** Gives [folder]'s shell item to [method] (SetDefaultFolder, SetFolder, at [slot]); a folder the shell can't name changes nothing. */
    private fun setFolder(method: String, dialog: MemorySegment, slot: Int, a: Arena, folder: String) {
        val out = a.allocate(ADDRESS)
        if (Api.shCreateItemFromParsingName.int(a.wide(folder), MemorySegment.NULL, IID_ISHELL_ITEM, out) < 0) return
        val item = out.get(ADDRESS, 0)
        try {
            WinRt.invoke("IFileDialog::$method", dialog, slot, item)
        } finally {
            WinRt.release(item)
        }
    }

    /** [item]'s file system path (`SIGDN_FILESYSPATH`). */
    private fun path(item: MemorySegment): File = Arena.ofConfined().use { a ->
        val out = a.allocate(ADDRESS)
        WinRt.invoke("IShellItem::GetDisplayName", item, GET_DISPLAY_NAME, SIGDN_FILESYSPATH, out)
        val text = out.get(ADDRESS, 0)
        try {
            File(text.wideString())
        } finally {
            Api.coTaskMemFree.invokeWithArguments(text)
        }
    }

    /**
     * The dialog's `IFileDialogEvents`, and the request's cancellation of the dialog while it is live.
     *
     * Cancelling presses the dialog's Cancel once its window is known (its first folder change) and until [disarm] (Show
     * returned): a cancellation before that is pressed as the window becomes known, or stops Show from starting
     * ([isCancelled], read right before it); one after it does nothing.
     */
    private class Events(private val request: FileDialogs.Request) : ComObject(VTABLE, listOf(IID_IFILE_DIALOG_EVENTS)) {
        // Guarded by this.
        private var window: MemorySegment? = null
        private var cancelled = false
        private var live = true

        init {
            request.whenCancelled(::cancel)
        }

        /** The request was cancelled: Show must not start. */
        val isCancelled: Boolean get() = synchronized(this) { cancelled }

        private fun cancel() = synchronized(this) {
            cancelled = true
            window?.let(::pressCancel)
        }

        /** Show has returned: the dialog's window is gone, and a cancellation from now on does nothing. */
        fun disarm() = synchronized(this) {
            live = false
            window = null
        }

        /** The first folder change: the dialog is up, and takes input. */
        private fun folderChanged(dialog: MemorySegment) {
            if (request.shown.isDone) return
            val hwnd = window(dialog)
            synchronized(this) {
                if (!live) return
                window = hwnd
                if (cancelled) pressCancel(hwnd)
            }
            request.shown.complete(hwnd.address())
        }

        private fun pressCancel(hwnd: MemorySegment) {
            Api.postMessageW.invokeWithArguments(hwnd, WM_COMMAND, IDCANCEL, 0L)
        }

        /** The dialog's window (`IOleWindow::GetWindow`). */
        private fun window(dialog: MemorySegment): MemorySegment {
            val window = WinRt.queryInterface(dialog, IID_IOLE_WINDOW)
            try {
                return WinRt.invokeForObject("IOleWindow::GetWindow", window, GET_WINDOW)
            } finally {
                WinRt.release(window)
            }
        }

        private companion object {
            val IID_IFILE_DIALOG_EVENTS = WinRt.guid("973510db-7d7f-452b-8975-74a85828d354")

            /** IFileDialogEvents' methods; E_NOTIMPL asks for the dialog's own handling. */
            val VTABLE = vtableOf(
                answering("OnFileOk", 1, S_OK),
                answering("OnFolderChanging", 2, S_OK),
                Method("OnFolderChange", 1, S_OK) { self, args ->
                    (self as Events).folderChanged(args[1])
                    S_OK
                },
                answering("OnSelectionChange", 1, S_OK),
                answering("OnShareViolation", 3, E_NOTIMPL),
                answering("OnTypeChange", 1, S_OK),
                answering("OnOverwrite", 3, E_NOTIMPL),
            )

            fun answering(name: String, parameters: Int, result: Int) = Method(name, parameters, result) { _, _ -> result }
        }
    }

    /** ole32's, shell32's and user32's functions, bound on first use. */
    private object Api {
        private val ole32 = SymbolLookup.libraryLookup("ole32", Arena.global())
        private val shell32 = SymbolLookup.libraryLookup("shell32", Arena.global())
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())

        val coInitializeEx = ole32.bind("CoInitializeEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
        val coUninitialize = ole32.bind("CoUninitialize", FunctionDescriptor.ofVoid())
        val coCreateInstance = ole32.bind("CoCreateInstance", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
        val coTaskMemFree = ole32.bind("CoTaskMemFree", FunctionDescriptor.ofVoid(ADDRESS))
        val shCreateItemFromParsingName = shell32.bind("SHCreateItemFromParsingName", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        val postMessageW = user32.bind("PostMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
    }
}
