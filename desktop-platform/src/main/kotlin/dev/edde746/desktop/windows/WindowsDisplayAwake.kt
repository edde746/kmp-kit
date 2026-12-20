package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.w
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Keeps the display awake on Windows through a thread's execution state (`SetThreadExecutionState`): while awake it
 * requires the display and the system, and `powercfg /requests` lists the app's process under DISPLAY and SYSTEM. The
 * state belongs to the thread that set it, so the library sets it on a thread of its own; Windows drops it when that
 * thread or the process ends, however it ends.
 *
 * That thread has one state, which every instance shares: it requires the display while any instance holds it, so one
 * holder's release doesn't undo another's request. [keepAwake] and [close] may be called on any thread: each hands its
 * work to that thread, in order, and returns. A call after [close] does nothing. Windows refusing the state goes to
 * [log]; when it refuses to drop the request as the last holder lets go, that thread ends, which drops it, and the next
 * holder's request is made on a new one.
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
            closed = true
            hold(false)
        }
    }

    private fun hold(awake: Boolean) {
        if (awake == holding) return
        if (awake) {
            holding = state.acquire()
            if (!holding) log.w(TAG) { "Windows refused to keep the display awake" }
        } else {
            holding = false
            if (!state.release()) {
                log.w(TAG) { "Windows refused to let the display sleep: its thread ends, which drops the request" }
                throw ExecutionState.ThreadEnds()
            }
        }
    }

    private companion object {
        const val TAG = "DisplayAwake"
    }
}

/**
 * A thread's execution state, counted over its holders: required while any holds it. [set] gets the new flags as the
 * count leaves or reaches 0, and answers 0 when Windows refuses them. The count is the holders' alone, whatever Windows
 * answers. The thread's alone.
 */
internal class ExecutionState(private val set: (flags: Int) -> Int) {
    private var holders = 0

    /** Holds the state; false, and nothing held, when Windows refused to require the display. */
    fun acquire(): Boolean {
        if (holders == 0 && set(ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED) == 0) return false
        holders++
        return true
    }

    /**
     * Lets go of one hold; false when it was the last and Windows refused to drop the request, which then stays until
     * the thread ends: its caller ends it ([ThreadEnds]).
     */
    fun release(): Boolean {
        check(holders > 0) { "released more than held" }
        holders--
        return holders > 0 || set(ES_CONTINUOUS) != 0
    }

    /**
     * Thrown out of a task of [thread] to end it: Windows drops the thread's request with it, and the executor runs the
     * next task on a new thread.
     */
    class ThreadEnds : RuntimeException("the execution state's thread ends")

    companion object {
        const val ES_SYSTEM_REQUIRED = 0x1
        const val ES_DISPLAY_REQUIRED = 0x2
        const val ES_CONTINUOUS = Int.MIN_VALUE // 0x80000000

        /**
         * The thread whose execution state every [WindowsDisplayAwake] sets: never shut down. A task that throws
         * [ThreadEnds] ends it, and the next task gets a new one, as a single-thread executor does.
         */
        val thread: Executor by lazy {
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "display-awake").apply {
                    isDaemon = true
                    setUncaughtExceptionHandler { _, e -> if (e !is ThreadEnds) DesktopLog.SystemLogger.w(TAG, e) { "the display's thread failed" } }
                }
            }
        }

        /** [thread]'s execution state, whichever thread runs it. */
        val shared: ExecutionState by lazy {
            val setThreadExecutionState =
                SymbolLookup.libraryLookup("kernel32", Arena.global()).bind("SetThreadExecutionState", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
            ExecutionState { flags -> setThreadExecutionState.int(flags) }
        }

        private const val TAG = "DisplayAwake"
    }
}
