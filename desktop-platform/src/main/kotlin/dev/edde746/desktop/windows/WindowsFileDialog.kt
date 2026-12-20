package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.FileDialogs
import dev.edde746.desktop.FileType
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.upcall
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.charset.StandardCharsets.UTF_16LE
import java.util.concurrent.ConcurrentHashMap

/**
 * Windows' common item dialog ([dev.edde746.desktop.FileDialogs] on Windows) through COM over FFM ([WinRt.call]):
 * `IFileDialog` from the open or save dialog's class, shown modal over the owner window (`IModalWindow::Show`, which
 * disables the owner until it closes), file system items only. Each call runs on the calling thread, in a
 * single-threaded apartment of its own for its length, and blocks until the user answers: call it off the owner's
 * thread, which keeps pumping its messages meanwhile.
 *
 * The dialog tells its [FileDialogs.Request] once it has opened its first folder (`IFileDialogEvents::OnFolderChange`):
 * the request's `shown` gets the dialog's window, and a cancellation of the request from then on (or before) presses
 * the dialog's Cancel.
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
    fun chooseFolder(owner: Long, title: String, folder: String?, request: FileDialogs.Request): File? =
        show(owner, CLSID_FILE_OPEN_DIALOG, FOS_PICKFOLDERS, request) { dialog, a ->
            setTitle(dialog, a, title)
            folder?.let { setFolder(dialog, a, it) }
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
            WinRt.invoke("IFileDialog::SetFileName", dialog, SET_FILE_NAME, a.allocateFrom(fileName, UTF_16LE))
            type?.let {
                setFileType(dialog, a, it)
                WinRt.invoke("IFileDialog::SetDefaultExtension", dialog, SET_DEFAULT_EXTENSION, a.allocateFrom(it.extension, UTF_16LE))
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
                val events = Events.make(a, request)
                try {
                    val defaults = WinRt.invokeForInt("IFileDialog::GetOptions", dialog, GET_OPTIONS)
                    WinRt.invoke("IFileDialog::SetOptions", dialog, SET_OPTIONS, defaults or options or FOS_FORCEFILESYSTEM)
                    setUp(dialog, a)
                    val cookie = WinRt.invokeForInt("IFileDialog::Advise", dialog, ADVISE, events)
                    val shown = try {
                        WinRt.call(dialog, SHOW, MemorySegment.ofAddress(owner))
                    } finally {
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
                    Events.forget(events)
                }
            }
        } catch (e: ComException) {
            throw IOException("the file dialog failed: ${e.message}", e)
        } finally {
            Api.coUninitialize.invokeWithArguments()
        }
    }

    private fun setTitle(dialog: MemorySegment, a: Arena, title: String) {
        if (title.isNotEmpty()) WinRt.invoke("IFileDialog::SetTitle", dialog, SET_TITLE, a.allocateFrom(title, UTF_16LE))
    }

    /** [type] as the dialog's one filter (`COMDLG_FILTERSPEC`: its name and `*.a;*.b`). */
    private fun setFileType(dialog: MemorySegment, a: Arena, type: FileType) {
        val spec = a.allocate(ADDRESS.byteSize() * 2)
        spec.set(ADDRESS, 0, a.allocateFrom(type.description, UTF_16LE))
        spec.set(ADDRESS, ADDRESS.byteSize(), a.allocateFrom(type.extensions.joinToString(";") { "*.$it" }, UTF_16LE))
        WinRt.invoke("IFileDialog::SetFileTypes", dialog, SET_FILE_TYPES, 1, spec)
    }

    /** Opens the dialog in [folder]; a folder the shell can't name keeps the dialog's own start. */
    private fun setFolder(dialog: MemorySegment, a: Arena, folder: String) {
        val out = a.allocate(ADDRESS)
        if (Api.shCreateItemFromParsingName.int(a.allocateFrom(folder, UTF_16LE), MemorySegment.NULL, IID_ISHELL_ITEM, out) < 0) return
        val item = out.get(ADDRESS, 0)
        try {
            WinRt.invoke("IFileDialog::SetFolder", dialog, SET_FOLDER, item)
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
            File(text.reinterpret(Long.MAX_VALUE).getString(0, UTF_16LE))
        } finally {
            Api.coTaskMemFree.invokeWithArguments(text)
        }
    }

    /**
     * The dialog's `IFileDialogEvents`: a COM object of a static vtable, its handler found by its address. It lives in
     * the arena of the [show] that made it, which releases the dialog (and with it the dialog's references) first; its
     * reference count is never what frees it, so AddRef and Release only answer.
     */
    private class Events(private val request: FileDialogs.Request) {
        private var opened = false

        /** The first folder change: the dialog is up. Its window goes to the request, which may cancel it from now on. */
        fun folderChanged(dialog: MemorySegment) {
            if (opened) return
            opened = true
            val window = WinRt.queryInterface(dialog, IID_IOLE_WINDOW)
            val hwnd = try {
                Arena.ofConfined().use { a ->
                    val out = a.allocate(ADDRESS)
                    WinRt.invoke("IOleWindow::GetWindow", window, GET_WINDOW, out)
                    out.get(ADDRESS, 0)
                }
            } finally {
                WinRt.release(window)
            }
            request.shown.complete(hwnd.address())
            request.whenCancelled { Api.postMessageW.invokeWithArguments(hwnd, WM_COMMAND, IDCANCEL, 0L) }
        }

        companion object {
            private const val S_OK = 0
            private const val E_NOINTERFACE = 0x80004002.toInt()
            private const val E_NOTIMPL = 0x80004001.toInt()
            private const val TAG = "Files"
            private val IID_IUNKNOWN = WinRt.guid("00000000-0000-0000-c000-000000000046")
            private val IID_IFILE_DIALOG_EVENTS = WinRt.guid("973510db-7d7f-452b-8975-74a85828d354")
            private val objects = ConcurrentHashMap<Long, Events>()

            /** A new events object for [request], in [arena]; [forget] it before the arena closes. */
            fun make(arena: Arena, request: FileDialogs.Request): MemorySegment {
                val self = arena.allocate(ADDRESS).also { it.set(ADDRESS, 0, vtable) }
                objects[self.address()] = Events(request)
                return self
            }

            fun forget(self: MemorySegment) {
                objects.remove(self.address())
            }

            private val vtable: MemorySegment by lazy {
                val lookup = MethodHandles.lookup()
                fun stub(name: String, params: Int): MemorySegment = Linker.nativeLinker().upcallStub(
                    lookup.findStatic(Events::class.java, name, MethodType.methodType(Int::class.java, List(params) { MemorySegment::class.java })),
                    FunctionDescriptor.of(JAVA_INT, *Array(params) { ADDRESS }),
                    Arena.global(),
                )
                Arena.global().allocate(ADDRESS.byteSize() * 10).also {
                    it.setAtIndex(ADDRESS, 0, stub("queryInterface", 3))
                    it.setAtIndex(ADDRESS, 1, stub("count", 1))
                    it.setAtIndex(ADDRESS, 2, stub("count", 1))
                    it.setAtIndex(ADDRESS, 3, stub("ok", 2)) // OnFileOk
                    it.setAtIndex(ADDRESS, 4, stub("ok", 3)) // OnFolderChanging
                    it.setAtIndex(ADDRESS, 5, stub("folderChange", 2)) // OnFolderChange
                    it.setAtIndex(ADDRESS, 6, stub("ok", 2)) // OnSelectionChange
                    it.setAtIndex(ADDRESS, 7, stub("notImplemented", 4)) // OnShareViolation: the default answer
                    it.setAtIndex(ADDRESS, 8, stub("ok", 2)) // OnTypeChange
                    it.setAtIndex(ADDRESS, 9, stub("notImplemented", 4)) // OnOverwrite: the default answer
                }
            }

            @JvmStatic
            fun queryInterface(self: MemorySegment, riid: MemorySegment, out: MemorySegment): Int =
                upcall(DesktopLog.SystemLogger, TAG, "QueryInterface", E_NOINTERFACE) {
                    val result = out.reinterpret(ADDRESS.byteSize())
                    val iid = riid.reinterpret(16)
                    if (iid.mismatch(IID_IUNKNOWN) != -1L && iid.mismatch(IID_IFILE_DIALOG_EVENTS) != -1L) {
                        result.set(ADDRESS, 0, MemorySegment.NULL)
                        return@upcall E_NOINTERFACE
                    }
                    result.set(ADDRESS, 0, self)
                    S_OK
                }

            @JvmStatic
            fun count(self: MemorySegment): Int = 1

            @JvmStatic
            fun ok(self: MemorySegment, dialog: MemorySegment): Int = S_OK

            @JvmStatic
            fun ok(self: MemorySegment, dialog: MemorySegment, item: MemorySegment): Int = S_OK

            @JvmStatic
            fun notImplemented(self: MemorySegment, dialog: MemorySegment, item: MemorySegment, response: MemorySegment): Int = E_NOTIMPL

            @JvmStatic
            fun folderChange(self: MemorySegment, dialog: MemorySegment): Int = upcall(DesktopLog.SystemLogger, TAG, "OnFolderChange", S_OK) {
                objects[self.address()]?.folderChanged(dialog)
                S_OK
            }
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
