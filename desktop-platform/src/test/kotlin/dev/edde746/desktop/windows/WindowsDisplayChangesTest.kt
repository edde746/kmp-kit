package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.bind
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.PBT_APMRESUMEAUTOMATIC
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.PBT_APMRESUMESUSPEND
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_DESTROY
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_DISPLAYCHANGE
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_POWERBROADCAST
import org.junit.Assume.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowsDisplayChangesTest {
    private val throwingLog = DesktopLog { _, _, _, _ -> throw AssertionError("the app's log") }

    /** Calls [procedure] as Windows does: through its native function pointer. */
    private fun callNatively(procedure: DisplayChangeProcedure, msg: Int, wParam: Long = 0L): Long = Arena.ofConfined().use { arena ->
        val windowProc = Linker.nativeLinker().downcallHandle(procedure.stub(arena), DisplayChangeProcedure.DESCRIPTOR)
        windowProc.invokeWithArguments(MemorySegment.NULL, msg, wParam, 0L) as Long
    }

    /**
     * What the app's callback throws, and what its log throws as it reports that, never unwinds into Windows (that
     * would end the JVM): the message still gets its default handling.
     */
    @Test
    fun aCallbackAndALogThatThrowNeverLeaveTheWindowProcedure() {
        val changes = AtomicInteger()
        val resumes = AtomicInteger()
        val procedure = DisplayChangeProcedure(
            onResume = { resumes.incrementAndGet(); throw IllegalStateException("the app's resume") },
            onChange = { changes.incrementAndGet(); throw AssertionError("the app's change") },
            log = throwingLog,
            default = { _, msg, _, _ -> msg.toLong() + 1000 },
            quit = {},
        )
        assertEquals(WM_DISPLAYCHANGE + 1000L, callNatively(procedure, WM_DISPLAYCHANGE))
        assertEquals(WM_POWERBROADCAST + 1000L, callNatively(procedure, WM_POWERBROADCAST, PBT_APMRESUMEAUTOMATIC))
        assertEquals(1, changes.get())
        assertEquals(1, resumes.get())
    }

    @Test
    fun aDefaultProcedureThatThrowsAnswersZero() {
        val quits = AtomicInteger()
        val procedure = DisplayChangeProcedure({}, {}, throwingLog, default = { _, _, _, _ -> throw AssertionError("DefWindowProcW") }, quit = { quits.incrementAndGet() })
        assertEquals(0L, callNatively(procedure, WM_DESTROY))
        assertEquals(1, quits.get(), "WM_DESTROY ends the pump")
    }

    /** Windows says twice that the system woke when the user woke it: the second message changes nothing. */
    @Test
    fun aWakeByTheUserResumesOnce() {
        val resumes = AtomicInteger()
        val procedure = DisplayChangeProcedure({ resumes.incrementAndGet() }, {}, throwingLog, default = { _, _, _, _ -> 1L }, quit = {})
        callNatively(procedure, WM_POWERBROADCAST, PBT_APMRESUMEAUTOMATIC)
        callNatively(procedure, WM_POWERBROADCAST, PBT_APMRESUMESUSPEND)
        assertEquals(1, resumes.get())
    }

    /** Each instance hears what Windows sends its own window until it is closed, whatever becomes of the other. */
    @Test
    fun everyInstanceHearsItsWindowUntilItCloses() {
        assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))
        val heard = CopyOnWriteArrayList<String>()
        val logged = CopyOnWriteArrayList<String>()
        fun listener(name: String) = WindowsDisplayChanges({ heard += "$name resume" }, { heard += "$name change" }, { _, _, message, _ -> logged += message })
        val first = listener("first")
        val second = listener("second")
        send(first, WM_DISPLAYCHANGE)
        send(second, WM_POWERBROADCAST, PBT_APMRESUMEAUTOMATIC)
        first.close()
        first.close()
        send(first, WM_DISPLAYCHANGE)
        send(second, WM_DISPLAYCHANGE)
        second.close()
        assertEquals(listOf("first change", "second resume", "second change"), heard)
        assertEquals(emptyList(), logged)
    }

    /** Sends [listener]'s window a message; its window procedure has handled it on return. */
    private fun send(listener: WindowsDisplayChanges, msg: Int, wParam: Long = 0L) {
        SymbolLookup.libraryLookup("user32", Arena.global())
            .bind("SendMessageW", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
            .invokeWithArguments(listener.window, msg, wParam, 0L)
    }
}
