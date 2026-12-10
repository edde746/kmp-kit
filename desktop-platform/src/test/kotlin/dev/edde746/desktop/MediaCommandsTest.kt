package dev.edde746.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [MediaSession]'s command contract, which both platforms' sessions keep through [MediaCommands]. */
class MediaCommandsTest {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "app-ui") }
    private val logged = LinkedBlockingQueue<Throwable>()
    private val commands = MediaCommands(dispatcher, { _, _, _, error -> error?.let(logged::add) }, "test")

    @AfterTest
    fun stop() = dispatcher.shutdownNow().let { }

    @Test
    fun aCommandRunsTheLatestHandlerOnTheDispatcher() {
        val ran = LinkedBlockingQueue<Pair<String, String>>()
        commands.attach { ran += "first" to Thread.currentThread().name }
        commands.attach { ran += "second $it" to Thread.currentThread().name }
        commands.deliver(MediaCommand.Pause)
        assertEquals("second Pause" to "app-ui", ran.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun hideOnAnotherThreadWhileAHandlerRunsEndsThePlaybacksQueuedCommands() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = LinkedBlockingQueue<MediaCommand>()
        commands.attach {
            entered.countDown()
            release.await()
            ran += it
        }
        commands.deliver(MediaCommand.Play)
        commands.deliver(MediaCommand.Next)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // hide() from another thread while the handler runs the first command: it doesn't wait for it, and the second,
        // queued on the dispatcher, never reaches the handler.
        val detached = CountDownLatch(1)
        thread { commands.detach(); detached.countDown() }
        assertTrue(detached.await(5, TimeUnit.SECONDS), "hide waits for no handler")
        release.countDown()
        assertEquals(MediaCommand.Play, ran.poll(5, TimeUnit.SECONDS))
        assertNull(ran.poll(300, TimeUnit.MILLISECONDS), "Next came after hide")
    }

    @Test
    fun aHandlerMayWaitForTheThreadThatShowsAndHides() {
        val player = Executors.newSingleThreadExecutor { Thread(it, "player") }
        try {
            val done = LinkedBlockingQueue<String>()
            commands.attach {
                // The player publishes its state and ends the playback on its own thread; the handler waits for it.
                player.submit {
                    commands.attach { }
                    commands.detach()
                }.get(5, TimeUnit.SECONDS)
                done += "handled $it"
            }
            commands.deliver(MediaCommand.Stop)
            assertEquals("handled Stop", done.poll(10, TimeUnit.SECONDS))
        } finally {
            player.shutdownNow()
        }
    }

    @Test
    fun aHandlerMayHideTheControlsItself() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        commands.attach {
            ran += it
            commands.detach()
        }
        commands.deliver(MediaCommand.Stop)
        commands.deliver(MediaCommand.Play)
        assertEquals(MediaCommand.Stop, ran.poll(5, TimeUnit.SECONDS))
        assertNull(ran.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aCommandQueuedBeforeHideNeverReachesTheNextPlaybacksHandler() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        manual.attach { ran += "old $it" }
        manual.deliver(MediaCommand.Stop)
        manual.detach()
        manual.attach { ran += "new $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(emptyList(), ran, "Stop belonged to the playback hidden before it ran")
    }

    @Test
    fun aCommandSentWhileNoPlaybackIsShownReachesNoneButOneSentAfterTheNextShowDoes() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        manual.attach { ran += "old $it" }
        manual.detach()
        // The OS sends it as its controls go away, and it runs after the next playback's show.
        manual.deliver(MediaCommand.Stop)
        manual.attach { ran += "new $it" }
        manual.deliver(MediaCommand.Pause)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("new Pause"), ran)
    }

    @Test
    fun afterCloseNoShowTakesTheCommandsWhicheverComesFirst() {
        for (showFirst in listOf(true, false)) {
            val queued = ArrayDeque<Runnable>()
            val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
            val ran = mutableListOf<String>()
            manual.attach { ran += "closed $it" }
            manual.close()
            if (showFirst) {
                manual.attach { ran += "after close $it" }
                manual.deliver(MediaCommand.Pause)
            } else {
                manual.deliver(MediaCommand.Pause)
                manual.attach { ran += "after close $it" }
            }
            while (queued.isNotEmpty()) queued.removeFirst().run()
            assertEquals(emptyList(), ran, if (showFirst) "a show after close" else "a command before the show after close")
        }
    }

    @Test
    fun aShowRefreshStillGetsTheCommandsOfItsPlayback() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        manual.attach { ran += "first $it" }
        manual.deliver(MediaCommand.Pause)
        manual.attach { ran += "refreshed $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("refreshed Pause"), ran)
    }

    @Test
    fun aHandlerThatThrowsIsLoggedAndTheNextCommandStillComes() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        commands.attach {
            if (it == MediaCommand.Play) throw AssertionError("the app's handler")
            ran += it
        }
        commands.deliver(MediaCommand.Play)
        commands.deliver(MediaCommand.Pause)
        assertEquals(MediaCommand.Pause, ran.poll(5, TimeUnit.SECONDS))
        assertEquals("the app's handler", logged.poll(5, TimeUnit.SECONDS)?.message)
    }
}
