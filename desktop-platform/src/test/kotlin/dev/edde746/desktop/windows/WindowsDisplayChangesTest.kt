package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.PBT_APMRESUMEAUTOMATIC
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_DESTROY
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_DISPLAYCHANGE
import dev.edde746.desktop.windows.DisplayChangeProcedure.Companion.WM_POWERBROADCAST
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun aPumpThatFailedDestroysItsWindowBeforeTheClassGoes() {
        val calls = mutableListOf<String>()
        val released = tearDown(
            windowLeft = true,
            destroy = { calls += "destroy"; true },
            unregister = { calls += "unregister"; true },
            lastError = { 0 },
            log = { _, _, _, _ -> },
        )
        assertEquals(listOf("destroy", "unregister"), calls)
        assertTrue(released, "the window procedure may be freed")
    }

    @Test
    fun aClassWindowsKeepsKeepsItsWindowProcedure() {
        val logged = mutableListOf<String>()
        val released = tearDown(
            windowLeft = false,
            destroy = { throw AssertionError("WM_QUIT came: the window is gone already") },
            unregister = { false },
            lastError = { 1412 },
            log = { _, _, message, _ -> logged += message },
        )
        assertFalse(released, "the window procedure stays allocated while a class refers to it")
        assertEquals(listOf("UnregisterClassW failed: error 1412"), logged)
    }
}
