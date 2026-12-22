package dev.edde746.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** [MediaSession]'s command contract, which both platforms' sessions keep through [MediaCommands]. */
class MediaCommandsTest {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "app-ui") }
    private val logged = LinkedBlockingQueue<Throwable>()
    private val commands = MediaCommands(dispatcher, { _, _, _, error -> error?.let(logged::add) }, "test")

    /** Attaches [handler]; the playback its commands belong to. */
    private fun MediaCommands.show(handler: (MediaCommand) -> Unit): Long {
        var shown = -1L
        attach(handler) { shown = it }
        return shown
    }

    @AfterTest
    fun stop() = dispatcher.shutdownNow().let { }

    @Test
    fun aCommandRunsTheLatestHandlerOnTheDispatcher() {
        val ran = LinkedBlockingQueue<Pair<String, String>>()
        commands.show { ran += "first" to Thread.currentThread().name }
        val shown = commands.show { ran += "second $it" to Thread.currentThread().name }
        commands.deliver(MediaCommand.Pause, shown)
        assertEquals("second Pause" to "app-ui", ran.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun hideOnAnotherThreadWhileAHandlerRunsEndsThePlaybacksQueuedCommands() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.show {
            entered.countDown()
            release.await()
            ran += it
        }
        commands.deliver(MediaCommand.Play, shown)
        commands.deliver(MediaCommand.Next, shown)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // hide() from another thread while the handler runs the first command: it doesn't wait for it, and the second,
        // queued on the dispatcher, never reaches the handler.
        val detached = CountDownLatch(1)
        thread { commands.detach { }; detached.countDown() }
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
            val shown = commands.show {
                // The player publishes its state and ends the playback on its own thread; the handler waits for it.
                player.submit {
                    commands.show { }
                    commands.detach { }
                }.get(5, TimeUnit.SECONDS)
                done += "handled $it"
            }
            commands.deliver(MediaCommand.Stop, shown)
            assertEquals("handled Stop", done.poll(10, TimeUnit.SECONDS))
        } finally {
            player.shutdownNow()
        }
    }

    @Test
    fun aHandlerMayHideTheControlsItself() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.show {
            ran += it
            commands.detach { }
        }
        commands.deliver(MediaCommand.Stop, shown)
        commands.deliver(MediaCommand.Play, shown)
        assertEquals(MediaCommand.Stop, ran.poll(5, TimeUnit.SECONDS))
        assertNull(ran.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aCommandQueuedBeforeHideNeverReachesTheNextPlaybacksHandler() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        val shown = manual.show { ran += "old $it" }
        manual.deliver(MediaCommand.Stop, shown)
        manual.detach { }
        manual.show { ran += "new $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(emptyList(), ran, "Stop belonged to the playback hidden before it ran")
    }

    @Test
    fun aCommandFromTheHiddenPlaybacksControlsReachesNoneEvenOnceTheNextShowHasAttached() {
        val queued = ArrayDeque<Runnable>()
        val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
        val ran = mutableListOf<String>()
        val old = manual.show { ran += "old $it" }
        manual.detach { }
        // The OS's controls still show the hidden playback: the native hide hasn't run. One command comes before the
        // next show, one after it attached but before its controls are published.
        manual.deliver(MediaCommand.Stop, old)
        val next = manual.show { ran += "new $it" }
        manual.deliver(MediaCommand.Next, old)
        // The next show's controls are up.
        manual.deliver(MediaCommand.Pause, next)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("new Pause"), ran)
    }

    @Test
    fun afterCloseNoShowTakesTheCommandsWhicheverComesFirst() {
        for (showFirst in listOf(true, false)) {
            val queued = ArrayDeque<Runnable>()
            val manual = MediaCommands({ queued += it }, { _, _, _, _ -> }, "test")
            val ran = mutableListOf<String>()
            val shown = manual.show { ran += "closed $it" }
            manual.close()
            if (showFirst) {
                manual.attach({ ran += "after close $it" }) { fail("a show after close queues nothing") }
                manual.deliver(MediaCommand.Pause, shown)
            } else {
                manual.deliver(MediaCommand.Pause, shown)
                manual.attach({ ran += "after close $it" }) { fail("a show after close queues nothing") }
            }
            while (queued.isNotEmpty()) queued.removeFirst().run()
            assertEquals(emptyList(), ran, if (showFirst) "a show after close" else "a command before the show after close")
        }
    }

    /** The session's thread runs the work it is given only later: it gets it in the order of the calls. */
    @Test
    fun aHideThatAShowFollowsBlanksNothing() {
        val done = mutableListOf<String>()
        val work = ArrayDeque<() -> Unit>()
        fun show(name: String) = commands.attach({ }) { work += { done += name } }
        fun hide() = commands.detach { token -> work += { if (commands.hides(token)) done += "hidden" } }
        show("first")
        hide()
        show("second")
        hide()
        hide()
        while (work.isNotEmpty()) work.removeFirst()()
        assertEquals(listOf("first", "second", "hidden"), done)

        hide()
        commands.close()
        while (work.isNotEmpty()) work.removeFirst()()
        assertEquals(listOf("first", "second", "hidden"), done, "after close the controls are released, not hidden")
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
        val shown = manual.show { ran += "first $it" }
        manual.deliver(MediaCommand.Pause, shown)
        manual.show { ran += "refreshed $it" }
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(listOf("refreshed Pause"), ran)
    }

    @Test
    fun aHandlerThatThrowsIsLoggedAndTheNextCommandStillComes() {
        val ran = LinkedBlockingQueue<MediaCommand>()
        val shown = commands.show {
            if (it == MediaCommand.Play) throw AssertionError("the app's handler")
            ran += it
        }
        commands.deliver(MediaCommand.Play, shown)
        commands.deliver(MediaCommand.Pause, shown)
        assertEquals(MediaCommand.Pause, ran.poll(5, TimeUnit.SECONDS))
        assertEquals("the app's handler", logged.poll(5, TimeUnit.SECONDS)?.message)
    }
}
