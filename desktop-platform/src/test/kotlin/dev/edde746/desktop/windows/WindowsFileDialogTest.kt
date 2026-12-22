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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The common item dialog over a window of another thread, as an app's UI thread has it: modal over its owner, which it
 * disables until it closes, and answering what the user chose. Each test waits for the dialog to have opened its first
 * folder (its request's `shown`), then presses one button. Windows only, on an interactive desktop.
 */
class WindowsFileDialogTest {
    @BeforeTest
    fun windowsOnly() = assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))

    private val answer = CompletableFuture<Result<File?>>()
    private val answered: (File?) -> Unit = { answer.complete(Result.success(it)) }
    private val failed: (IOException) -> Unit = { answer.complete(Result.failure(it)) }

    private fun dialogs(owner: OwnerWindow) = FileDialogs(DialogParent.Win32(owner.hwnd), Executor(Runnable::run), log = { _, _, _, _ -> })

    /** The open dialog's window, once it takes input. */
    private fun FileDialogs.shown(): Long = checkNotNull(openRequest).shown.get(30, TimeUnit.SECONDS)

    private fun answer(): File? = answer.get(30, TimeUnit.SECONDS).getOrThrow()

    @Test
    fun aCancelledSaveDialogAnswersNullAndGivesItsOwnerBack() = OwnerWindow().use { owner ->
        val dialogs = dialogs(owner)
        dialogs.chooseSaveFile("Export", "export", FileType("JSON", "json"), answered, failed)
        val dialog = dialogs.shown()
        assertEquals("Export", Win32.text(dialog))
        assertFalse(Win32.isEnabled(owner.hwnd), "the owner is disabled while its dialog shows")
        Win32.press(dialog, IDCANCEL)
        assertNull(answer())
        assertTrue(Win32.isEnabled(owner.hwnd), "the owner takes input again")
    }

    @Test
    fun aNameSavedWithoutAnExtensionGetsTheTypes() = OwnerWindow().use { owner ->
        val name = "kit-dialog-${System.nanoTime()}"
        val dialogs = dialogs(owner)
        dialogs.chooseSaveFile("Export", name, FileType("JSON", "json"), answered, failed)
        Win32.press(dialogs.shown(), IDOK)
        assertEquals("$name.json", answer()?.name)
    }

    /** However its path is spelled: with forward slashes, through a parent. */
    @Test
    fun theFolderPickerOpensAtTheInitialFolder() = OwnerWindow().use { owner ->
        val folder = Files.createTempDirectory("kit-dialog").toFile()
        try {
            val dialogs = dialogs(owner)
            dialogs.chooseDirectory("Downloads", "${folder.path.replace('\\', '/')}/../${folder.name}", answered, failed)
            Win32.press(dialogs.shown(), IDOK)
            assertEquals(folder.canonicalFile, answer()?.canonicalFile)
        } finally {
            folder.delete()
        }
    }

    /**
     * Closing the window's dialogs while one shows fails its call at once and cancels the dialog; the window is free
     * again only once the dialog has gone (and given its owner back).
     */
    @Test
    fun closingTheDialogsEndsTheOpenOne() {
        OwnerWindow().use { owner ->
            val dialogs = dialogs(owner)
            dialogs.chooseOpenFile("Open", null, answered, failed)
            val request = checkNotNull(dialogs.openRequest)
            dialogs.shown()
            dialogs.close()
            assertIs<IOException>(answer.get(0, TimeUnit.SECONDS).exceptionOrNull())
            request.ended.get(30, TimeUnit.SECONDS)
            assertTrue(Win32.isEnabled(owner.hwnd), "the dialog is gone")
        }
    }

    /** A request cancelled before its dialog shows (its window closing) shows none. */
    @Test
    fun aRequestCancelledBeforeShowShowsNoDialog() {
        OwnerWindow().use { owner ->
            val request = FileDialogs.Request({}, {})
            request.cancel()
            assertNull(WindowsFileDialog.chooseOpen(owner.hwnd, "Open", null, request))
            assertFalse(request.shown.isDone, "no dialog opened")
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
        private val getDlgItem = user32.bind("GetDlgItem", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val isWindowEnabled = user32.bind("IsWindowEnabled", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        private val getWindowTextW = user32.bind("GetWindowTextW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT))
        private val getCurrentThreadId = kernel32.bind("GetCurrentThreadId", FunctionDescriptor.of(JAVA_INT))

        private const val WS_OVERLAPPEDWINDOW = 0x00CF0000
        private const val WS_VISIBLE = 0x10000000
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

        fun isEnabled(hwnd: Long): Boolean = isWindowEnabled.int(ptr(hwnd)) != 0

        fun text(hwnd: Long): String = Arena.ofConfined().use { a ->
            val buffer = a.allocate(JAVA_CHAR, 256)
            val length = getWindowTextW.int(ptr(hwnd), buffer, 256)
            String(CharArray(length) { buffer.getAtIndex(JAVA_CHAR, it.toLong()) })
        }

        /** Clicks [dialog]'s button [id] (OK, Cancel). */
        fun press(dialog: Long, id: Int) {
            val button = getDlgItem.invokeWithArguments(ptr(dialog), id) as MemorySegment
            check(button.address() != 0L) { "the dialog has no button $id" }
            check(postMessageW.int(button, BM_CLICK, 0L, 0L) != 0) { "PostMessageW failed" }
        }
    }

    private companion object {
        const val IDOK = 1
        const val IDCANCEL = 2
    }
}
