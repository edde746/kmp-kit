package dev.edde746.desktop.windows

import dev.edde746.desktop.DialogParent
import dev.edde746.desktop.FileDialogs
import dev.edde746.desktop.FileType
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_CHAR
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.charset.StandardCharsets.UTF_16LE
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The common item dialog over a window of another thread, as an app's UI thread has it: modal over its owner, which it
 * disables until it closes, and answering what the user chose. Windows only, on an interactive desktop.
 */
class WindowsFileDialogTest {
    @BeforeTest
    fun windowsOnly() = assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))

    private val answer = CompletableFuture<Result<File?>>()
    private val dialogs = FileDialogs(Executor(Runnable::run), log = { _, _, _, _ -> })
    private val answered: (File?) -> Unit = { answer.complete(Result.success(it)) }
    private val failed: (IOException) -> Unit = { answer.complete(Result.failure(it)) }

    @Test
    fun aCancelledSaveDialogAnswersNullAndGivesItsOwnerBack() = OwnerWindow().use { owner ->
        dialogs.chooseSaveFile(DialogParent.Win32(owner.hwnd), "Export", "export", FileType("JSON", "json"), answered, failed)
        val dialog = owner.awaitDialog()
        assertEquals("Export", Win32.text(dialog))
        assertFalse(Win32.isEnabled(owner.hwnd), "the owner is disabled while its dialog shows")
        assertNull(press(dialog, IDCANCEL))
        assertTrue(Win32.isEnabled(owner.hwnd), "the owner takes input again")
    }

    @Test
    fun aNameSavedWithoutAnExtensionGetsTheTypes() = OwnerWindow().use { owner ->
        val name = "kit-dialog-${System.nanoTime()}"
        dialogs.chooseSaveFile(DialogParent.Win32(owner.hwnd), "Export", name, FileType("JSON", "json"), answered, failed)
        assertEquals("$name.json", press(owner.awaitDialog(), IDOK)?.name)
    }

    @Test
    fun theFolderPickerOpensAtTheInitialFolder() = OwnerWindow().use { owner ->
        val folder = Files.createTempDirectory("kit-dialog").toFile()
        try {
            dialogs.chooseDirectory(DialogParent.Win32(owner.hwnd), "Downloads", folder.path, answered, failed)
            assertEquals(folder.canonicalFile, press(owner.awaitDialog(), IDOK)?.canonicalFile)
        } finally {
            folder.delete()
        }
    }

    /**
     * Presses [dialog]'s button [id] until the dialog answers (a press before it has taken in its folder does nothing),
     * for 30 s at most, and returns the answer.
     */
    private fun press(dialog: Long, id: Int): File? {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (true) {
            Win32.press(dialog, id)
            try {
                return answer.get(250, TimeUnit.MILLISECONDS).getOrThrow()
            } catch (_: TimeoutException) {
                assertTrue(System.nanoTime() < deadline, "the dialog answers within 30 s")
            }
        }
    }

    /** A visible top-level window on a thread of its own that pumps its messages, as an app's UI thread does. */
    private class OwnerWindow : AutoCloseable {
        private val created = CompletableFuture<Pair<Long, Int>>()
        private val thread = Thread({
            val hwnd = Win32.createWindow()
            created.complete(hwnd to Win32.currentThreadId())
            Win32.pump()
        }, "owner").apply { isDaemon = true; start() }
        private val window = created.get(10, TimeUnit.SECONDS)
        val hwnd: Long = window.first

        /** The dialog [hwnd] owns, once it shows. */
        fun awaitDialog(): Long {
            val deadline = System.nanoTime() + 30_000_000_000L
            while (true) {
                Win32.ownedDialog(hwnd)?.let { return it }
                assertTrue(System.nanoTime() < deadline, "the dialog shows within 30 s")
                Thread.sleep(50)
            }
        }

        override fun close() {
            Win32.close(hwnd, window.second)
            thread.join(10_000)
        }
    }

    private object Win32 {
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
        private val kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global())
        private val createWindowExW = user32.bind(
            "CreateWindowExW",
            FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
        )
        private val getMessageW = user32.bind("GetMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT))
        private val translateMessage = user32.bind("TranslateMessage", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        private val dispatchMessageW = user32.bind("DispatchMessageW", FunctionDescriptor.of(JAVA_LONG, ADDRESS))
        private val postMessageW = user32.bind("PostMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
        private val postThreadMessageW = user32.bind("PostThreadMessageW", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG))
        private val findWindowExW = user32.bind("FindWindowExW", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        private val getWindow = user32.bind("GetWindow", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val getDlgItem = user32.bind("GetDlgItem", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val isWindowEnabled = user32.bind("IsWindowEnabled", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        private val getWindowTextW = user32.bind("GetWindowTextW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT))
        private val getCurrentThreadId = kernel32.bind("GetCurrentThreadId", FunctionDescriptor.of(JAVA_INT))

        private const val WS_OVERLAPPEDWINDOW = 0x00CF0000
        private const val WS_VISIBLE = 0x10000000
        private const val GW_OWNER = 4
        private const val WM_CLOSE = 0x0010
        private const val WM_QUIT = 0x0012
        private const val BM_CLICK = 0x00F5

        private fun ptr(hwnd: Long) = MemorySegment.ofAddress(hwnd)

        fun createWindow(): Long = Arena.ofConfined().use { a ->
            val window = createWindowExW.invokeWithArguments(
                0, a.allocateFrom("STATIC", UTF_16LE), a.allocateFrom("Owner", UTF_16LE), WS_OVERLAPPEDWINDOW or WS_VISIBLE,
                100, 100, 480, 320, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL,
            ) as MemorySegment
            check(window.address() != 0L) { "CreateWindowExW failed" }
            window.address()
        }

        fun currentThreadId(): Int = getCurrentThreadId.int()

        /** Dispatches this thread's messages until WM_QUIT. */
        fun pump() = Arena.ofConfined().use { a ->
            val msg = a.allocate(48)
            while (getMessageW.int(msg, MemorySegment.NULL, 0, 0) > 0) {
                translateMessage.invokeWithArguments(msg)
                dispatchMessageW.invokeWithArguments(msg)
            }
        }

        /** Closes [hwnd] (its class's default procedure destroys it on its thread), then ends [thread]'s pump. */
        fun close(hwnd: Long, thread: Int) {
            postMessageW.invokeWithArguments(ptr(hwnd), WM_CLOSE, 0L, 0L)
            postThreadMessageW.invokeWithArguments(thread, WM_QUIT, 0L, 0L)
        }

        /** The dialog box (`#32770`) [owner] owns; null while there is none. */
        fun ownedDialog(owner: Long): Long? = Arena.ofConfined().use { a ->
            val dialogClass = a.allocateFrom("#32770", UTF_16LE)
            fun after(window: MemorySegment) = findWindowExW.invokeWithArguments(MemorySegment.NULL, window, dialogClass, MemorySegment.NULL) as MemorySegment
            var window = after(MemorySegment.NULL)
            while (window.address() != 0L && (getWindow.invokeWithArguments(window, GW_OWNER) as MemorySegment).address() != owner) window = after(window)
            window.address().takeIf { it != 0L }
        }

        fun isEnabled(hwnd: Long): Boolean = isWindowEnabled.int(ptr(hwnd)) != 0

        fun text(hwnd: Long): String = Arena.ofConfined().use { a ->
            val buffer = a.allocate(JAVA_CHAR, 256)
            val length = getWindowTextW.int(ptr(hwnd), buffer, 256)
            String(CharArray(length) { buffer.getAtIndex(JAVA_CHAR, it.toLong()) })
        }

        /** Clicks [dialog]'s button [id] (OK, Cancel); nothing once the dialog is gone. */
        fun press(dialog: Long, id: Int) {
            val button = getDlgItem.invokeWithArguments(ptr(dialog), id) as MemorySegment
            if (button.address() != 0L) postMessageW.invokeWithArguments(button, BM_CLICK, 0L, 0L)
        }
    }

    private companion object {
        const val IDOK = 1
        const val IDCANCEL = 2
    }
}
