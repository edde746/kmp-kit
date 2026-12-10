package dev.edde746.desktop.windows

import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/** A window or monitor rectangle in physical pixels. */
internal data class WinRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** The user32 and DWM calls of [dev.edde746.desktop.DesktopWindow] on Windows: borderless fullscreen and the frame's colours. */
internal object Win32Window {
    const val WS_CAPTION = 0x00C00000
    const val WS_THICKFRAME = 0x00040000
    const val WS_SYSMENU = 0x00080000
    const val WS_MINIMIZEBOX = 0x00020000
    const val WS_MAXIMIZEBOX = 0x00010000
    const val SWP_FRAMECHANGED = 0x20
    private const val SWP_NOZORDER = 0x4
    private const val GWL_STYLE = -16
    private const val SW_SHOWNORMAL = 1
    private const val PLACEMENT_BYTES = 44
    private const val MONITOR_DEFAULTTONEAREST = 2
    private const val WM_NCACTIVATE = 0x0086

    /** DWMWA_USE_IMMERSIVE_DARK_MODE: 20 since Windows 10 20H1, 19 on the builds before it (1809 to 1909). */
    private val DARK_MODE_ATTRIBUTES = intArrayOf(20, 19)

    private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
    private val dwmapi = SymbolLookup.libraryLookup("dwmapi", Arena.global())
    private val setWindowPos = user32.bind("SetWindowPos", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
    private val getWindowRect = user32.bind("GetWindowRect", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val getWindowLongPtrW = user32.bind("GetWindowLongPtrW", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT))
    private val setWindowLongPtrW = user32.bind("SetWindowLongPtrW", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG))
    private val monitorFromWindow = user32.bind("MonitorFromWindow", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
    private val getMonitorInfoW = user32.bind("GetMonitorInfoW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val isZoomed = user32.bind("IsZoomed", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val isWindowVisible = user32.bind("IsWindowVisible", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val getForegroundWindow = user32.bind("GetForegroundWindow", FunctionDescriptor.of(ADDRESS))
    private val defWindowProcW = user32.bind("DefWindowProcW", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
    private val getWindowPlacement = user32.bind("GetWindowPlacement", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val setWindowPlacement = user32.bind("SetWindowPlacement", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val dwmSetWindowAttribute = dwmapi.bind("DwmSetWindowAttribute", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT))
    private val dwmGetWindowAttribute = dwmapi.bind("DwmGetWindowAttribute", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT))

    private fun ptr(hwnd: Long) = MemorySegment.ofAddress(hwnd)

    fun style(hwnd: Long): Long = getWindowLongPtrW.invokeWithArguments(ptr(hwnd), GWL_STYLE) as Long

    fun setStyle(hwnd: Long, style: Long) {
        setWindowLongPtrW.invokeWithArguments(ptr(hwnd), GWL_STYLE, style)
    }

    fun isZoomed(hwnd: Long): Boolean = isZoomed.int(ptr(hwnd)) != 0

    fun setPos(hwnd: Long, rect: WinRect, flags: Int) {
        check(setWindowPos.int(ptr(hwnd), MemorySegment.NULL, rect.left, rect.top, rect.width, rect.height, flags or SWP_NOZORDER) != 0) { "SetWindowPos failed" }
    }

    fun windowRect(hwnd: Long): WinRect = Arena.ofConfined().use { a ->
        val rect = a.allocate(16)
        check(getWindowRect.int(ptr(hwnd), rect) != 0) { "GetWindowRect failed" }
        rect.toRect()
    }

    /** The whole rect of the monitor nearest to [hwnd]. */
    fun monitorRect(hwnd: Long): WinRect = monitorInfo(hwnd).first

    /** The whole rect and the work area (without the taskbar) of the monitor nearest to [hwnd]. */
    private fun monitorInfo(hwnd: Long): Pair<WinRect, WinRect> = Arena.ofConfined().use { a ->
        val monitor = monitorFromWindow.invokeWithArguments(ptr(hwnd), MONITOR_DEFAULTTONEAREST) as MemorySegment
        val info = a.allocate(40) // MONITORINFO: cbSize, rcMonitor, rcWork, dwFlags
        info.set(JAVA_INT, 0, 40)
        check(getMonitorInfoW.int(monitor, info) != 0) { "GetMonitorInfoW failed" }
        info.asSlice(4, 16).toRect() to info.asSlice(20, 16).toRect()
    }

    /**
     * Restores maximized [hwnd] in place at [rect] and maximizes it again, through its `WINDOWPLACEMENT` (44 bytes: its
     * show state and its restored rect, in the coordinates of the monitor's work area): no move or resize, but a state
     * change AWT takes the window's size and insets from.
     */
    fun remaximize(hwnd: Long, rect: WinRect) = Arena.ofConfined().use { a ->
        val maximized = a.allocate(PLACEMENT_BYTES.toLong())
        maximized.set(JAVA_INT, 0, PLACEMENT_BYTES)
        check(getWindowPlacement.int(ptr(hwnd), maximized) != 0) { "GetWindowPlacement failed" }
        val (bounds, work) = monitorInfo(hwnd)
        val dx = work.left - bounds.left
        val dy = work.top - bounds.top
        val normal = a.allocate(PLACEMENT_BYTES.toLong()).copyFrom(maximized)
        normal.set(JAVA_INT, 4, 0) // flags
        normal.set(JAVA_INT, 8, SW_SHOWNORMAL)
        intArrayOf(rect.left - dx, rect.top - dy, rect.right - dx, rect.bottom - dy)
            .forEachIndexed { i, v -> normal.set(JAVA_INT, 28L + 4 * i, v) } // rcNormalPosition
        check(setWindowPlacement.int(ptr(hwnd), normal) != 0) { "SetWindowPlacement failed" }
        check(setWindowPlacement.int(ptr(hwnd), maximized) != 0) { "SetWindowPlacement failed" }
    }

    /**
     * Draws [hwnd]'s title bar and frame [dark] or light whatever Windows' mode (DWMWA_USE_IMMERSIVE_DARK_MODE), and
     * repaints a shown window's frame at once. Fails loudly if DWM refuses it.
     */
    fun useFrame(hwnd: Long, dark: Boolean) = Arena.ofConfined().use { a ->
        val value = a.allocateFrom(JAVA_INT, if (dark) 1 else 0)
        check(DARK_MODE_ATTRIBUTES.any { dwmSetWindowAttribute.int(ptr(hwnd), it, value, 4) == 0 }) {
            "Windows refused a ${if (dark) "dark" else "light"} frame for window $hwnd (DwmSetWindowAttribute)"
        }
        if (isWindowVisible.int(ptr(hwnd)) != 0) {
            // DWM repaints the frame on its next activation change: one off and on again, in the state it is in.
            val active = (getForegroundWindow.invokeWithArguments() as MemorySegment).address() == hwnd
            defWindowProcW.invokeWithArguments(ptr(hwnd), WM_NCACTIVATE, if (active) 0L else 1L, 0L)
            defWindowProcW.invokeWithArguments(ptr(hwnd), WM_NCACTIVATE, if (active) 1L else 0L, 0L)
        }
    }

    /** Whether DWM draws [hwnd]'s title bar and frame dark, as it reports it. Fails loudly if it can't. */
    fun hasDarkFrame(hwnd: Long): Boolean = Arena.ofConfined().use { a ->
        val value = a.allocate(JAVA_INT)
        check(DARK_MODE_ATTRIBUTES.any { dwmGetWindowAttribute.int(ptr(hwnd), it, value, 4) == 0 }) {
            "Windows can't say whether window $hwnd's frame is dark (DwmGetWindowAttribute)"
        }
        value.get(JAVA_INT, 0) != 0
    }

    private fun MemorySegment.toRect() = WinRect(get(JAVA_INT, 0), get(JAVA_INT, 4), get(JAVA_INT, 8), get(JAVA_INT, 12))
}
