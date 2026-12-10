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

    @Test
    fun theFlagsTheJvmLacksAreNamed() {
        // The test JVM exports sun.awt (as an app's flags do), and this JDK has no sun.awt.windows to export.
        assertEquals(emptyList(), DesktopWindow.missingFlags(windows = false, x11 = false))
        assertEquals(listOf("--add-exports=java.desktop/sun.awt.windows=ALL-UNNAMED"), DesktopWindow.missingFlags(windows = true, x11 = false))
    }

    @Test
    fun aWindowThatRefusesTheChromeIsLoggedAndTheOthersStillGetIt() {
        val applied = mutableListOf<String>()
        val logged = mutableListOf<Throwable>()
        DesktopWindow.eachLogged(listOf("main", "settings", "about"), { _, _, _, error -> error?.let(logged::add) }) { window ->
            if (window == "settings") throw IllegalStateException("DWM refused it")
            applied += window
        }
        assertEquals(listOf("main", "about"), applied)
        assertEquals(listOf("DWM refused it"), logged.map { it.message })
    }
}
