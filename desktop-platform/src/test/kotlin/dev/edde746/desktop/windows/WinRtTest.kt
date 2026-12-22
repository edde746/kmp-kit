package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class WinRtTest {
    @Test
    fun parameterizedInterfaceIdsMatchTheWindowsSdk() {
        // IVector<String> (windows.foundation.collections.h).
        assertEquals(
            UUID.fromString("98b9acc1-4b56-532e-ac73-03d5291cca90"),
            WinRt.parameterizedIid("pinterface({913337e9-11a1-4345-a3a2-4e7f956e222d};string)"),
        )
        // TypedEventHandler<SystemMediaTransportControls, SystemMediaTransportControlsButtonPressedEventArgs> (windows.media.h).
        assertEquals(
            UUID.fromString("0557e996-7b23-5bae-aa81-ea0d671143a4"),
            WinRt.parameterizedIid(
                "pinterface({9de1c534-6ae1-11e0-84e1-18a905bcc53f};" +
                    "rc(Windows.Media.SystemMediaTransportControls;{99fa3ff4-1742-42a6-902e-087d41f965ec});" +
                    "rc(Windows.Media.SystemMediaTransportControlsButtonPressedEventArgs;{b7f47116-a56f-4dc8-9e11-92031f4a87c2}))",
            ),
        )
    }

    /**
     * The runtime calls a delegate through native code: what the app's handler throws, and what its log throws as it
     * reports that, must not unwind into the caller, which would end the JVM. The calls go through the delegate's
     * vtable as the runtime makes them (any OS can call an upcall stub).
     */
    @Test
    fun aHandlerAndALogThatThrowNeverLeaveTheDelegatesNativeMethods() {
        val invoked = AtomicInteger()
        val log = DesktopLog { _, _, _, _ -> throw AssertionError("the app's log") }
        val iid = WinRt.guid("b7f47116-a56f-4dc8-9e11-92031f4a87c2")
        val delegate = WinRt.Delegate(iid, log) { _, _ ->
            invoked.incrementAndGet()
            throw AssertionError("the app's handler")
        }
        assertEquals(0, WinRt.call(delegate.pointer, 3, MemorySegment.NULL, MemorySegment.NULL), "Invoke answers S_OK")
        assertEquals(1, invoked.get())
        Arena.ofConfined().use { a ->
            val out = a.allocate(ADDRESS)
            assertEquals(0, WinRt.call(delegate.pointer, 0, iid, out), "QueryInterface for its own interface")
            assertEquals(delegate.pointer.address(), out.get(ADDRESS, 0).address())
            assertEquals(0x80004002.toInt(), WinRt.call(delegate.pointer, 0, WinRt.guid("973510db-7d7f-452b-8975-74a85828d354"), out), "another interface: E_NOINTERFACE")
            assertEquals(0L, out.get(ADDRESS, 0).address(), "and a NULL pointer")
            assertEquals(0x80004003.toInt(), WinRt.call(delegate.pointer, 0, iid, MemorySegment.NULL), "a NULL out pointer: E_POINTER")
        }
        assertEquals(1, WinRt.call(delegate.pointer, 2), "Release drops QueryInterface's reference")
        delegate.release()
        assertEquals(0, WinRt.call(delegate.pointer, 3, MemorySegment.NULL, MemorySegment.NULL), "a released delegate's Invoke is S_OK too")
        assertEquals(1, invoked.get(), "and runs nothing")
    }
}
