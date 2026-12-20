package dev.edde746.desktop.windows

import dev.edde746.desktop.FileType
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.charset.StandardCharsets.UTF_16LE

/**
 * Windows' common item dialog ([dev.edde746.desktop.FileDialogs] on Windows) through COM over FFM ([WinRt.call]):
 * `IFileDialog` from the open or save dialog's class, shown modal over the owner window (`IModalWindow::Show`, which
 * disables the owner until it closes), file system items only. Each call runs on the calling thread, in a
 * single-threaded apartment of its own for its length, and blocks until the user answers: call it off the owner's
 * thread, which keeps pumping its messages meanwhile.
 */
internal object WindowsFileDialog {
    private val CLSID_FILE_OPEN_DIALOG = WinRt.guid("dc1c5a9c-e88a-4dde-a5a1-60f82a20aef7")
    private val CLSID_FILE_SAVE_DIALOG = WinRt.guid("c0b4e2f3-ba21-4773-8dba-335ec946eb8b")
    private val IID_IFILE_DIALOG = WinRt.guid("42f85136-db7e-439c-85f1-e4075d135fc8")
    private val IID_ISHELL_ITEM = WinRt.guid("43826d1e-e718-42ee-bc55-a1e261c37bfe")

    // IFileDialog's vtable: IUnknown 0-2, IModalWindow::Show 3, then its own methods in order.
    private const val SHOW = 3
    private const val SET_FILE_TYPES = 4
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

    private const val FOS_PICKFOLDERS = 0x20
    private const val FOS_FORCEFILESYSTEM = 0x40
    private const val COINIT_APARTMENTTHREADED = 0x2
    private const val COINIT_DISABLE_OLE1DDE = 0x4
    private const val CLSCTX_INPROC_SERVER = 0x1

    /** `HRESULT_FROM_WIN32(ERROR_CANCELLED)`: Show's answer when the user cancels. */
    private const val CANCELLED = 0x800704C7.toInt()

    /** The folder picker, opened at [folder] (an existing folder) when given. */
    fun chooseFolder(owner: Long, title: String, folder: String?): File? = show(owner, CLSID_FILE_OPEN_DIALOG, FOS_PICKFOLDERS) { dialog, a ->
        setTitle(dialog, a, title)
        folder?.let { setFolder(dialog, a, it) }
    }

    /** The open dialog, listing [type]'s files when given. */
    fun chooseOpen(owner: Long, title: String, type: FileType?): File? = show(owner, CLSID_FILE_OPEN_DIALOG, 0) { dialog, a ->
        setTitle(dialog, a, title)
        type?.let { setFileType(dialog, a, it) }
    }

    /** The save dialog, [fileName] proposed; with a [type] it lists that type's files and adds its extension to a name typed without one. */
    fun chooseSave(owner: Long, title: String, fileName: String, type: FileType?): File? = show(owner, CLSID_FILE_SAVE_DIALOG, 0) { dialog, a ->
        setTitle(dialog, a, title)
        WinRt.invoke("IFileDialog::SetFileName", dialog, SET_FILE_NAME, a.allocateFrom(fileName, UTF_16LE))
        type?.let {
            setFileType(dialog, a, it)
            WinRt.invoke("IFileDialog::SetDefaultExtension", dialog, SET_DEFAULT_EXTENSION, a.allocateFrom(it.extension, UTF_16LE))
        }
    }

    /**
     * Makes the dialog of [clsid] with its default options plus [options], sets it up ([setUp]), shows it over [owner]
     * and answers the chosen item's path; null when the user cancelled.
     */
    private fun show(owner: Long, clsid: MemorySegment, options: Int, setUp: (MemorySegment, Arena) -> Unit): File? {
        val initialized = Api.coInitializeEx.int(MemorySegment.NULL, COINIT_APARTMENTTHREADED or COINIT_DISABLE_OLE1DDE)
        if (initialized < 0) throw IOException("the file dialog failed", ComException("CoInitializeEx", initialized))
        try {
            return Arena.ofConfined().use { a ->
                val out = a.allocate(ADDRESS)
                WinRt.check("CoCreateInstance(FileDialog)", Api.coCreateInstance.int(clsid, MemorySegment.NULL, CLSCTX_INPROC_SERVER, IID_IFILE_DIALOG, out))
                val dialog = out.get(ADDRESS, 0)
                try {
                    val defaults = WinRt.invokeForInt("IFileDialog::GetOptions", dialog, GET_OPTIONS)
                    WinRt.invoke("IFileDialog::SetOptions", dialog, SET_OPTIONS, defaults or options or FOS_FORCEFILESYSTEM)
                    setUp(dialog, a)
                    val shown = WinRt.call(dialog, SHOW, MemorySegment.ofAddress(owner))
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

    /** ole32's and shell32's functions, bound on first use. */
    private object Api {
        private val ole32 = SymbolLookup.libraryLookup("ole32", Arena.global())
        private val shell32 = SymbolLookup.libraryLookup("shell32", Arena.global())

        val coInitializeEx = ole32.bind("CoInitializeEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
        val coUninitialize = ole32.bind("CoUninitialize", FunctionDescriptor.ofVoid())
        val coCreateInstance = ole32.bind("CoCreateInstance", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
        val coTaskMemFree = ole32.bind("CoTaskMemFree", FunctionDescriptor.ofVoid(ADDRESS))
        val shCreateItemFromParsingName = shell32.bind("SHCreateItemFromParsingName", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
    }
}
