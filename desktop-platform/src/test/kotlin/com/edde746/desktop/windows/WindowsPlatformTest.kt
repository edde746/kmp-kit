package com.edde746.desktop.windows

import com.edde746.desktop.DesktopWindow
import com.edde746.desktop.secrets.WindowsCredentialStore
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Win32 and Credential Manager paths themselves: Windows only. */
class WindowsPlatformTest {
    @BeforeTest
    fun windowsOnly() = assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))

    @Test
    fun theChromeFollowsTheAppsThemeInEveryWindow() {
        assumeFalse("a desktop", GraphicsEnvironment.isHeadless())
        SwingUtilities.invokeAndWait {
            val shown = JFrame("shown").apply { setSize(400, 300); isVisible = true }
            try {
                DesktopWindow.useChrome(dark = true)
                assertTrue(DesktopWindow.hasDarkChrome(shown), "a window already shown")
                val later = JFrame("later").apply { pack() }
                assertTrue(DesktopWindow.hasDarkChrome(later), "a window made after")
                later.dispose()
                DesktopWindow.useChrome(dark = false)
                assertFalse(DesktopWindow.hasDarkChrome(shown), "back to light")
            } finally {
                shown.dispose()
            }
        }
    }

    @Test
    fun aMaximizedWindowIsMaximizedAgainAfterFullscreen() {
        assumeFalse("a desktop", GraphicsEnvironment.isHeadless())
        lateinit var frame: JFrame
        lateinit var window: DesktopWindow
        SwingUtilities.invokeAndWait {
            frame = JFrame("fullscreen").apply { setSize(400, 300); isVisible = true; extendedState = Frame.MAXIMIZED_BOTH }
            window = DesktopWindow(frame)
        }
        try {
            eventually("maximized") { frame.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH }
            SwingUtilities.invokeAndWait { window.setFullscreen(true) }
            eventually("the monitor covered") { frame.bounds == frame.graphicsConfiguration.bounds }
            SwingUtilities.invokeAndWait { window.setFullscreen(false) }
            eventually("maximized again") { frame.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH }
            assertFalse(window.isFullscreen)
        } finally {
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!check()) {
            assertTrue(System.nanoTime() < deadline, "$what within 5 s")
            Thread.sleep(20)
        }
    }

    @Test
    fun twoDisplayChangeListenersCoexistAndClose() {
        val first = WindowsDisplayChanges(onResume = {}, onChange = {}, log = { _, _, _, _ -> })
        val second = WindowsDisplayChanges(onResume = {}, onChange = {}, log = { _, _, _, _ -> })
        first.close()
        first.close()
        second.close()
    }

    @Test
    fun theUsersFoldersAreKnown() {
        assertNotNull(WindowsKnownFolders.documents())
        assertNotNull(WindowsKnownFolders.videos())
    }

    @Test
    fun credentialsAreStoredInPartsAndDeletedByPrefix() = runBlocking {
        val prefix = "test.${System.nanoTime()}."
        val store = WindowsCredentialStore("org.example.desktop-platform-test/")
        val large = ByteArray(10_000) { it.toByte() }
        try {
            store.put("${prefix}large", large)
        } catch (e: IllegalStateException) {
            // A session without an interactive logon's credentials (a service, an SSH session) has no Credential Manager.
            if (e.message?.contains("error 1312") == true) assumeNoException("an interactive logon", e)
            throw e
        }
        store.put("${prefix}other.small", byteArrayOf(1, 2, 3))
        assertContentEquals(large, store.get("${prefix}large"))
        store.deleteAll("${prefix}large")
        assertNull(store.get("${prefix}large"))
        assertContentEquals(byteArrayOf(1, 2, 3), store.get("${prefix}other.small"))
        store.deleteAll(prefix)
        assertNull(store.get("${prefix}other.small"))
    }
}
