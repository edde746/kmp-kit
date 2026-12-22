package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.offer
import dev.edde746.desktop.w
import dev.edde746.desktop.worker
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * Keeps the display awake on Windows through a thread's execution state (`SetThreadExecutionState`): while awake it
 * requires the display and the system, and `powercfg /requests` lists the app's process under DISPLAY and SYSTEM.
 *
 * The state belongs to the thread that set it, so each instance has a thread of its own, which [close] ends: Windows
 * drops the request with the thread, even one it refused to drop before. A refusal goes to [log].
 */
public class WindowsDisplayAwake(private val log: DesktopLog = DesktopLog.SystemLogger) : DisplayAwake {
    private val thread = worker("display-awake")

    /** The thread's state requires the display; the thread's own. */
    private var holding = false

    override fun keepAwake(awake: Boolean) {
        thread.offer { hold(awake) }
    }

    override fun close() {
        thread.offer { hold(false) }
        thread.shutdown()
    }

    private fun hold(awake: Boolean) {
        if (awake == holding) return
        val flags = if (awake) ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED else ES_CONTINUOUS
        if (Api.setThreadExecutionState.int(flags) != 0) {
            holding = awake
        } else {
            log.w("DisplayAwake") { if (awake) "Windows refused to keep the display awake" else "Windows refused to let the display sleep" }
        }
    }

    private companion object {
        const val ES_SYSTEM_REQUIRED = 0x1
        const val ES_DISPLAY_REQUIRED = 0x2
        const val ES_CONTINUOUS = 0x80000000.toInt()
    }

    /** kernel32's function, bound on first use. */
    private object Api {
        val setThreadExecutionState =
            SymbolLookup.libraryLookup("kernel32", Arena.global()).bind("SetThreadExecutionState", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
    }
}
