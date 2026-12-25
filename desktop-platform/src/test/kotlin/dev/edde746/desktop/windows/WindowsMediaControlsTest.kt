package dev.edde746.desktop.windows

import dev.edde746.desktop.MediaKind
import dev.edde746.desktop.MediaState
import dev.edde746.desktop.PlaybackStatus
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import org.junit.Assume.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.charset.StandardCharsets.UTF_16LE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsMediaControlsTest {
    private val video = MediaState(
        title = "Arrival", subtitle = "Episode 1", artworkUrl = "https://example.com/cover.png", durationSeconds = 240.0,
        positionSeconds = 15.0, rate = 1.0, status = PlaybackStatus.PLAYING, canPlayPause = true, canSeek = true,
        canSkipNext = true, canSkipPrevious = false,
    )

    /** Clients advance the position from the last timeline: a resume or a stall's end at the same position needs a new one. */
    @Test
    fun aChangeOfStatusOrRateNeedsANewTimeline() {
        for (status in PlaybackStatus.entries - PlaybackStatus.PLAYING) assertFalse(video.copy(status = status).sameTimeline(video), "$status to PLAYING")
        assertFalse(video.sameTimeline(video.copy(rate = 1.5)))
        assertFalse(video.sameTimeline(video.copy(positionSeconds = 16.0)))
        assertFalse(video.sameTimeline(video.copy(durationSeconds = 241.0)))
        assertFalse(video.sameTimeline(video.copy(canSeek = false)))
        assertFalse(video.sameTimeline(video.copy(positionAdvances = false)))
        assertTrue(video.sameTimeline(video.copy(title = "Departure", canSkipNext = false)))
    }

    /** SMTC takes a rate of 0, at which its clients leave the position where it is. */
    @Test
    fun aPositionThatStandsStillHasARateOfZero() {
        assertEquals(1.5, video.copy(rate = 1.5).timelineRate)
        assertEquals(0.0, video.copy(rate = 1.5, positionAdvances = false).timelineRate)
    }

    /** Windows only: every call to the system succeeds, on a real window; a failed one would be logged. */
    @Test
    fun theControlsOfAWindowShowHideAndCloseWithoutAFailure() {
        assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))
        val logged = ConcurrentLinkedQueue<String>()
        val loading = CountDownLatch(1)
        HiddenWindow().use { window ->
            val controls = WindowsMediaControls(
                loader = { _, _ -> loading.countDown(); byteArrayOf(1, 2, 3) },
                window = { window.hwnd },
                dispatcher = Executor(Runnable::run),
                log = { _, _, message, error -> logged += "$message ${error?.stackTraceToString().orEmpty()}" },
            )
            controls.show(video) { }
            val attached = loading.await(30, TimeUnit.SECONDS)
            Thread.sleep(300) // so that the image reaches the thumbnail too, which nothing here can see
            controls.show(video.copy(kind = MediaKind.MUSIC, album = "Selected Works", status = PlaybackStatus.PAUSED)) { }
            controls.hide()
            controls.show(video) { }
            controls.close()
            assertEquals(emptyList(), logged.toList())
            assertTrue(attached, "the controls attached and asked for the artwork")
        }
    }

    /** A top-level window that never shows, on a thread that pumps its messages. */
    private class HiddenWindow : AutoCloseable {
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
        private val createWindowExW = user32.bind(
            "CreateWindowExW",
            FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
        )
        private val destroyWindow = user32.bind("DestroyWindow", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        private val getMessageW = user32.bind("GetMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT))
        private val dispatchMessageW = user32.bind("DispatchMessageW", FunctionDescriptor.of(JAVA_LONG, ADDRESS))
        private val postMessageW = user32.bind("PostMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
        private val created = CompletableFuture<MemorySegment>()
        private val thread = Thread(::run, "hidden-window").apply { isDaemon = true; start() }
        private val window = created.get(10, TimeUnit.SECONDS).also { check(it.address() != 0L) { "CreateWindowExW failed" } }
        val hwnd: Long = window.address()

        private fun run() = Arena.ofConfined().use { a ->
            val window = createWindowExW.invokeWithArguments(
                0, a.allocateFrom("STATIC", UTF_16LE), a.allocateFrom("Media", UTF_16LE), WS_OVERLAPPEDWINDOW,
                0, 0, 480, 320, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL,
            ) as MemorySegment
            created.complete(window)
            val msg = a.allocate(48, 8)
            while (getMessageW.int(msg, MemorySegment.NULL, 0, 0) > 0) dispatchMessageW.invokeWithArguments(msg)
            destroyWindow.invokeWithArguments(window)
            Unit
        }

        override fun close() {
            postMessageW.invokeWithArguments(window, WM_QUIT, 0L, 0L)
            thread.join(10_000)
        }

        private companion object {
            const val WS_OVERLAPPEDWINDOW = 0x00CF0000
            const val WM_QUIT = 0x0012
        }
    }
}
