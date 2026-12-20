package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.w
import dev.edde746.desktop.worker
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.util.concurrent.Executor

/**
 * Keeps the display awake on Windows through a thread's execution state (`SetThreadExecutionState`): while awake it
 * requires the display and the system, and `powercfg /requests` lists the app's process under DISPLAY and SYSTEM. The
 * state belongs to the thread that set it, so the library sets it on a thread of its own, which lives as long as the
 * process; Windows drops it when the process ends, however it ends.
 *
 * That thread has one state, which every instance shares: it requires the display while any instance holds it, so one
 * holder's release doesn't undo another's request. [keepAwake] and [close] may be called on any thread: each hands its
 * work to that thread, in order, and returns. A call after [close] does nothing. Windows refusing the state goes to
 * [log].
 */
public class WindowsDisplayAwake : DisplayAwake {
    private val thread: Executor
    private val state: ExecutionState
    private val log: DesktopLog

    // Two constructors rather than a public one delegating to an internal primary: Kotlin's ABI dump leaves out a
    // public constructor that delegates to an internal primary.
    public constructor(log: DesktopLog = DesktopLog.SystemLogger) {
        thread = ExecutionState.thread
        state = ExecutionState.shared
        this.log = log
    }

    internal constructor(thread: Executor, state: ExecutionState, log: DesktopLog) {
        this.thread = thread
        this.state = state
        this.log = log
    }

    // The thread's.
    private var holding = false
    private var closed = false

    override fun keepAwake(awake: Boolean) {
        thread.execute { if (!closed) hold(awake) }
    }

    override fun close() {
        thread.execute {
            if (closed) return@execute
            hold(false)
            closed = true
        }
    }

    private fun hold(awake: Boolean) {
        if (awake == holding) return
        try {
            if (awake) state.acquire() else state.release()
            holding = awake
        } catch (e: IllegalStateException) {
            log.w(TAG, e) { "the display's execution state didn't change" }
        }
    }

    private companion object {
        const val TAG = "DisplayAwake"
    }
}

/**
 * A thread's execution state, counted over its holders: required while any holds it ([set] gets the new flags as the
 * count leaves or reaches 0, and answers 0 when Windows refuses them, which throws [IllegalStateException]). The
 * thread's alone.
 */
internal class ExecutionState(private val set: (flags: Int) -> Int) {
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

        /** The thread whose execution state every [WindowsDisplayAwake] sets: never shut down. */
        val thread: Executor by lazy { worker("display-awake") }

        /** [thread]'s execution state. */
        val shared: ExecutionState by lazy {
            val setThreadExecutionState =
                SymbolLookup.libraryLookup("kernel32", Arena.global()).bind("SetThreadExecutionState", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
            ExecutionState { flags -> setThreadExecutionState.int(flags) }
        }
    }
}
