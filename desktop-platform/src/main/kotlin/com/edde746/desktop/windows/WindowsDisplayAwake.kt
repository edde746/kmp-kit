package com.edde746.desktop.windows

import com.edde746.desktop.DisplayAwake
import com.edde746.desktop.bind
import com.edde746.desktop.int
import java.awt.EventQueue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * Keeps the display awake on Windows through the event thread's execution state (`SetThreadExecutionState`): while
 * awake it requires the display and the system, and `powercfg /requests` lists the app's process under DISPLAY and
 * SYSTEM. The state belongs to the thread that set it, so it is the AWT event thread's, and Windows drops it when that
 * thread or the process ends, however it ends.
 *
 * The event thread has one state, which every instance shares: it requires the display while any instance holds it,
 * so one holder's release doesn't undo another's request. [keepAwake] runs on the event thread; [close] releases this
 * instance's hold there (at once when called on it, else as the event thread's next work).
 */
public class WindowsDisplayAwake : DisplayAwake {
    private val state: EventThreadState

    // Two secondary constructors rather than an internal primary one: Kotlin's ABI dump leaves a public no-argument
    // constructor out when it delegates to an internal primary.
    public constructor() {
        state = EventThreadState.shared
    }

    internal constructor(state: EventThreadState) {
        this.state = state
    }

    private var holding = false
    private var closed = false

    override fun keepAwake(awake: Boolean) {
        check(EventQueue.isDispatchThread()) { "the execution state belongs to the event thread" }
        check(!closed) { "keepAwake after close" }
        hold(awake)
    }

    override fun close() {
        if (EventQueue.isDispatchThread()) release() else EventQueue.invokeLater(::release)
    }

    private fun release() {
        if (closed) return
        hold(false)
        closed = true
    }

    private fun hold(awake: Boolean) {
        if (awake == holding) return
        if (awake) state.acquire() else state.release()
        holding = awake
    }
}

/**
 * The AWT event thread's execution state, counted over its holders: required while any holds it ([set] gets the new
 * flags as the count leaves or reaches 0). The event thread's alone.
 */
internal class EventThreadState(private val set: (flags: Int) -> Int) {
    private var holders = 0

    fun acquire() {
        if (holders == 0) apply(ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED)
        holders++
    }

    fun release() {
        check(holders > 0) { "released more than held" }
        if (holders == 1) apply(ES_CONTINUOUS)
        holders--
    }

    private fun apply(flags: Int) {
        check(set(flags) != 0) { "SetThreadExecutionState(0x${flags.toUInt().toString(16)}) failed" }
    }

    companion object {
        const val ES_SYSTEM_REQUIRED = 0x1
        const val ES_DISPLAY_REQUIRED = 0x2
        const val ES_CONTINUOUS = Int.MIN_VALUE // 0x80000000

        val shared: EventThreadState by lazy {
            val setThreadExecutionState =
                SymbolLookup.libraryLookup("kernel32", Arena.global()).bind("SetThreadExecutionState", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
            EventThreadState { flags -> setThreadExecutionState.int(flags) }
        }
    }
}
