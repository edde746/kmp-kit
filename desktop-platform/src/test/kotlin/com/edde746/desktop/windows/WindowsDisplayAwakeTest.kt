package com.edde746.desktop.windows

import com.edde746.desktop.windows.EventThreadState.Companion.ES_CONTINUOUS
import com.edde746.desktop.windows.EventThreadState.Companion.ES_DISPLAY_REQUIRED
import com.edde746.desktop.windows.EventThreadState.Companion.ES_SYSTEM_REQUIRED
import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WindowsDisplayAwakeTest {
    private val awake = ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED

    /** The event thread's execution state as SetThreadExecutionState sets it, and every call. */
    private val calls = mutableListOf<Int>()
    private val state = EventThreadState { flags -> calls += flags; 1 }

    private fun onEventThread(block: () -> Unit) = EventQueue.invokeAndWait(block)

    @Test
    fun theDisplayStaysAwakeWhileAnyHolderWantsIt() = onEventThread {
        val player = WindowsDisplayAwake(state)
        val preview = WindowsDisplayAwake(state)
        player.keepAwake(true)
        preview.keepAwake(true)
        player.keepAwake(true)
        assertEquals(listOf(awake), calls, "one request, however many hold it")
        player.keepAwake(false)
        assertEquals(listOf(awake), calls, "the preview still holds it")
        preview.keepAwake(false)
        assertEquals(listOf(awake, ES_CONTINUOUS), calls)
    }

    @Test
    fun closingAHolderReleasesItsHoldOnce() = onEventThread {
        val player = WindowsDisplayAwake(state)
        val preview = WindowsDisplayAwake(state)
        player.keepAwake(true)
        preview.keepAwake(true)
        player.close()
        player.close()
        assertEquals(listOf(awake), calls, "the preview's hold stays")
        preview.close()
        assertEquals(listOf(awake, ES_CONTINUOUS), calls)
        assertFailsWith<IllegalStateException> { player.keepAwake(true) }
    }

    @Test
    fun closeFromAnotherThreadReleasesOnTheEventThread() {
        val player = WindowsDisplayAwake(state)
        onEventThread { player.keepAwake(true) }
        player.close()
        onEventThread { assertEquals(listOf(awake, ES_CONTINUOUS), calls) }
    }
}
