package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.windows.ExecutionState.Companion.ES_CONTINUOUS
import dev.edde746.desktop.windows.ExecutionState.Companion.ES_DISPLAY_REQUIRED
import dev.edde746.desktop.windows.ExecutionState.Companion.ES_SYSTEM_REQUIRED
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WindowsDisplayAwakeTest {
    private val awake = ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED

    /** The thread's execution state as SetThreadExecutionState sets it, and every call. */
    private val calls = mutableListOf<Int>()
    private val state = ExecutionState { flags -> calls += flags; 1 }

    /** The state's thread: its work waits here until [runQueued]. */
    private val queued = ArrayDeque<Runnable>()
    private val thread = Executor { queued += it }

    private fun runQueued() {
        while (queued.isNotEmpty()) queued.removeFirst().run()
    }

    private val warnings = mutableListOf<String>()
    private val log = DesktopLog { _, _, message, _ -> warnings += message }

    private fun holder() = WindowsDisplayAwake(thread, state, log)

    @Test
    fun theDisplayStaysAwakeWhileAnyHolderWantsIt() {
        val player = holder()
        val preview = holder()
        player.keepAwake(true)
        preview.keepAwake(true)
        player.keepAwake(true)
        runQueued()
        assertEquals(listOf(awake), calls, "one request, however many hold it")
        player.keepAwake(false)
        runQueued()
        assertEquals(listOf(awake), calls, "the preview still holds it")
        preview.keepAwake(false)
        runQueued()
        assertEquals(listOf(awake, ES_CONTINUOUS), calls)
    }

    @Test
    fun closingAHolderReleasesItsHoldOnce() {
        val player = holder()
        val preview = holder()
        player.keepAwake(true)
        preview.keepAwake(true)
        player.close()
        player.close()
        runQueued()
        assertEquals(listOf(awake), calls, "the preview's hold stays")
        preview.close()
        player.keepAwake(true)
        runQueued()
        assertEquals(listOf(awake, ES_CONTINUOUS), calls, "a closed holder holds nothing again")
    }

    /** The execution state is a thread's: every call only hands its work to the state's thread. */
    @Test
    fun theStateChangesOnlyOnItsThread() {
        val player = holder()
        player.keepAwake(true)
        player.close()
        assertEquals(emptyList(), calls)
        runQueued()
        assertEquals(listOf(awake, ES_CONTINUOUS), calls)
    }

    @Test
    fun aStateWindowsRefusesIsLoggedAndAskedForAgain() {
        var refuse = true
        val refusing = ExecutionState { flags -> calls += flags; if (refuse) 0 else 1 }
        val player = WindowsDisplayAwake(Executor(Runnable::run), refusing, log)
        player.keepAwake(true)
        assertTrue(warnings.isNotEmpty(), "logged")
        refuse = false
        player.keepAwake(true)
        assertEquals(listOf(awake, awake), calls)
    }

    /**
     * A release Windows refuses as the last holder lets go ends the state's thread (which drops the request), and the
     * holders' count stays right: the next holder asks for the display again.
     */
    @Test
    fun aRefusedFinalReleaseEndsTheThreadAndTheNextHolderAsksAgain() {
        var refuseRelease = true
        val state = ExecutionState { flags -> calls += flags; if (flags == ES_CONTINUOUS && refuseRelease) 0 else 1 }
        var threadsEnded = 0
        val thread = Executor { task ->
            try {
                task.run()
            } catch (_: ExecutionState.ThreadEnds) {
                threadsEnded++
            }
        }
        val player = WindowsDisplayAwake(thread, state, log)
        player.keepAwake(true)
        player.close()
        assertEquals(1, threadsEnded)
        refuseRelease = false
        val next = WindowsDisplayAwake(thread, state, log)
        next.keepAwake(true)
        next.keepAwake(false)
        assertEquals(listOf(awake, ES_CONTINUOUS, awake, ES_CONTINUOUS), calls)
        assertEquals(1, threadsEnded)
    }
}
