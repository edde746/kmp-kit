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
        val shown = commands.attach { ran += "second $it" to Thread.currentThread().name }!!
        commands.deliver(MediaCommand.Pause, shown.playback)
        assertEquals("second Pause" to "app-ui", ran.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun hideOnAnotherThreadWhileAHandlerRunsEndsThePlaybacksQueuedCommands() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.attach {
            entered.countDown()
            release.await()
            ran += it
        }
        commands.deliver(MediaCommand.Play, shown!!.playback)
        commands.deliver(MediaCommand.Next, shown.playback)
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
            val shown = commands.attach {
                // The player publishes its state and ends the playback on its own thread; the handler waits for it.
                player.submit {
                    commands.attach { }
                    commands.detach()
                }.get(5, TimeUnit.SECONDS)
                done += "handled $it"
            }
            commands.deliver(MediaCommand.Stop, shown!!.playback)
            assertEquals("handled Stop", done.poll(10, TimeUnit.SECONDS))
        } finally {
            player.shutdownNow()
        }
    }

    @Test
    fun aHandlerMayHideTheControlsItself() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.attach {
            ran += it
            commands.detach()
        }
        commands.deliver(MediaCommand.Stop, shown!!.playback)
        commands.deliver(MediaCommand.Play, shown.playback)
        assertEquals(MediaCommand.Stop, ran.poll(5, TimeUnit.SECONDS))
        assertNull(ran.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aCommandQueuedBeforeHideNeverReachesTheNextPlaybacksHandler() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        val shown = manual.attach { ran += "old $it" }!!
        manual.deliver(MediaCommand.Stop, shown.playback)
        manual.detach()
        manual.attach { ran += "new $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(emptyList(), ran, "Stop belonged to the playback hidden before it ran")
    }

    @Test
    fun aCommandFromTheHiddenPlaybacksControlsReachesNoneEvenOnceTheNextShowHasAttached() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        val old = manual.attach { ran += "old $it" }!!
        manual.detach()
        // The OS's controls still show the hidden playback: the native hide hasn't run. One command comes before the
        // next show, one after it attached but before its controls are published.
        manual.deliver(MediaCommand.Stop, old.playback)
        val next = manual.attach { ran += "new $it" }!!
        manual.deliver(MediaCommand.Next, old.playback)
        // The next show's controls are up.
        manual.deliver(MediaCommand.Pause, next.playback)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("new Pause"), ran)
    }

    @Test
    fun afterCloseNoShowTakesTheCommandsWhicheverComesFirst() {
        for (showFirst in listOf(true, false)) {
            val queued = ArrayDeque<Runnable>()
            val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
            val ran = mutableListOf<String>()
            val shown = manual.attach { ran += "closed $it" }!!
            manual.close()
            if (showFirst) {
                assertNull(manual.attach { ran += "after close $it" }, "a show after close attaches nothing")
                manual.deliver(MediaCommand.Pause, shown.playback)
            } else {
                manual.deliver(MediaCommand.Pause, shown.playback)
                assertNull(manual.attach { ran += "after close $it" }, "a show after close attaches nothing")
            }
            while (queued.isNotEmpty()) queued.removeFirst().run()
            assertEquals(emptyList(), ran, if (showFirst) "a show after close" else "a command before the show after close")
        }
    }

    /** The session's thread runs a show's and a hide's work after both calls: the later call's work is the one done. */
    @Test
    fun theSessionsWorkFollowsTheLastOfAShowAndAHide() {
        val showThenHide = MediaCommands({ it.run() }, { _, _, _, _ -> }, "test")
        val shown = showThenHide.attach { }!!
        val hidden = showThenHide.detach()
        assertFalse(showThenHide.publishes(shown), "a show's work posted after the hide that overtook it")
        assertTrue(showThenHide.hides(hidden))

        val hideThenShow = MediaCommands({ it.run() }, { _, _, _, _ -> }, "test")
        hideThenShow.attach { }
        val token = hideThenShow.detach()
        val next = hideThenShow.attach { }!!
        assertFalse(hideThenShow.hides(token), "a hide's work posted after the show that overtook it")
        assertTrue(hideThenShow.publishes(next))

        hideThenShow.close()
        assertFalse(hideThenShow.publishes(next), "a show's work queued before close")
        assertFalse(hideThenShow.hides(token))
    }

    /** Two refreshes of one playback whose work reaches the session's thread out of order: the older one is dropped. */
    @Test
    fun anOlderRefreshPostedAfterANewerOneIsDropped() {
        val session = MediaCommands({ it.run() }, { _, _, _, _ -> }, "test")
        val older = session.attach { }!!
        val newer = session.attach { }!!
        assertTrue(session.publishes(newer))
        assertFalse(session.publishes(older), "the older refresh, delayed past the newer one")
        val latest = session.attach { }!!
        assertTrue(session.publishes(latest), "a refresh after them still comes through")
    }

    @Test
    fun ofConcurrentClosesOneReleasesTheControls() {
        repeat(50) {
            val session = MediaCommands({ it.run() }, { _, _, _, _ -> }, "test")
            val start = CountDownLatch(1)
            val won = LinkedBlockingQueue<Boolean>()
            val closers = (1..4).map { thread { start.await(); won += session.close() } }
            start.countDown()
            closers.forEach { it.join() }
            assertEquals(listOf(false, false, false, true), won.sorted())
        }
    }

    @Test
    fun aShowRefreshStillGetsTheCommandsOfItsPlayback() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        val shown = manual.attach { ran += "first $it" }!!
        manual.deliver(MediaCommand.Pause, shown.playback)
        manual.attach { ran += "refreshed $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("refreshed Pause"), ran)
    }

    @Test
    fun aHandlerThatThrowsIsLoggedAndTheNextCommandStillComes() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.attach {
            if (it == MediaCommand.Play) throw AssertionError("the app's handler")
            ran += it
        }
        commands.deliver(MediaCommand.Play, shown!!.playback)
        commands.deliver(MediaCommand.Pause, shown.playback)
        assertEquals(MediaCommand.Pause, ran.poll(5, TimeUnit.SECONDS))
        assertEquals("the app's handler", logged.poll(5, TimeUnit.SECONDS)?.message)
    }
}
