package dev.edde746.desktop

import dev.edde746.desktop.linux.xftDpi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopWindowTest {
    @Test
    fun underX11ComposeScalesThePartOfXftDpiAwtLeavesOut() {
        assertEquals(1.7f, DesktopWindow.composeScale(x11 = true, xftScale = 1.7, awtScale = 1.0), "KDE at 170 %: AWT draws at 1")
        assertEquals(1.25f, DesktopWindow.composeScale(x11 = true, xftScale = 2.5, awtScale = 2.0), "AWT already draws at 2")
        assertEquals(1f, DesktopWindow.composeScale(x11 = true, xftScale = null, awtScale = 2.0), "no Xft.dpi: AWT's own scale")
        assertEquals(1f, DesktopWindow.composeScale(x11 = false, xftScale = 1.7, awtScale = 1.0), "Wayland and Windows scale in AWT")
    }

    @Test
    fun xftDpiIsReadFromTheResourceString() {
        assertEquals(163.0, xftDpi("Xcursor.size:\t24\nXft.dpi:\t163\nXft.antialias:\t1\n"))
        assertNull(xftDpi("Xcursor.size:\t24\n"))
        assertNull(xftDpi("Xft.dpi.extra: 120\n"), "another resource")
    }
}
