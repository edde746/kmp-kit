package dev.edde746.desktop.windows

import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.wideString
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.file.Path

/** The user's known folders, where Explorer has them (moved by the user, redirected to OneDrive): `SHGetKnownFolderPath`. */
public object WindowsKnownFolders {
    private val FOLDERID_VIDEOS = WinRt.guid("18989b1d-99b5-455b-841c-ab7c74e4ddfc")
    private val FOLDERID_DOCUMENTS = WinRt.guid("fdd39ad0-238f-46af-adb4-6c85480369c7")

    /** The user's Videos folder (`FOLDERID_Videos`); null when Windows can't tell. */
    public fun videos(): Path? = path(FOLDERID_VIDEOS)

    /** The user's Documents folder (`FOLDERID_Documents`); null when Windows can't tell. */
    public fun documents(): Path? = path(FOLDERID_DOCUMENTS)

    private fun path(folder: MemorySegment): Path? = Arena.ofConfined().use { a ->
        val out = a.allocate(ADDRESS)
        val result = Api.shGetKnownFolderPath.int(folder, 0, MemorySegment.NULL, out)
        val text = out.get(ADDRESS, 0)
        try {
            if (result != 0 || text.address() == 0L) null else Path.of(text.wideString())
        } finally {
            // The buffer is the caller's to free, even when the call fails.
            Api.coTaskMemFree.invokeWithArguments(text)
        }
    }

    /** shell32's and ole32's functions, bound on first use. */
    private object Api {
        private val shell32 = SymbolLookup.libraryLookup("shell32", Arena.global())
        private val ole32 = SymbolLookup.libraryLookup("ole32", Arena.global())

        val shGetKnownFolderPath = shell32.bind("SHGetKnownFolderPath", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
        val coTaskMemFree = ole32.bind("CoTaskMemFree", FunctionDescriptor.ofVoid(ADDRESS))
    }
}
