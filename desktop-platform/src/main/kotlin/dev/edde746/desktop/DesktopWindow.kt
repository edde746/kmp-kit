package dev.edde746.desktop

import dev.edde746.desktop.linux.X11
import dev.edde746.desktop.windows.Win32Window
import dev.edde746.desktop.windows.WinRect
import java.awt.AWTEvent
import java.awt.Component
import java.awt.Dialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.HierarchyEvent
import javax.swing.JFrame

/**
 * Per-OS behaviour of an app's main window (a Swing frame; Compose Desktop's `ComposeWindow` is one). Call on the AWT
 * event thread.
 *
 * Fullscreen on Windows is borderless, done in Win32: the caption and frame styles go, then the window covers its
 * monitor. Not AWT's exclusive fullscreen there: Skiko clears its layer opaque in it, and leaving it restores the window
 * at the wrong size at a fractional scale. A maximized window stays maximized while it covers the monitor; as it leaves,
 * given back its old rect, its frame fits the work area again but AWT keeps the content at the monitor's size (under the
 * taskbar), so it is then restored in place and maximized again: no move or resize, a state change AWT lays the content
 * out from. On Linux the compositor's fullscreen (AWT's full-screen window, which JetBrains Runtime makes the window
 * manager's, and which a `ComposeWindow`'s placement reports); a window maximized as it went fullscreen is maximized
 * again as it leaves, where the window manager would restore its floating size.
 *
 * Reaching the native windows takes JVM flags: `--add-exports=java.desktop/sun.awt=ALL-UNNAMED` everywhere,
 * `--add-exports=java.desktop/sun.awt.windows=ALL-UNNAMED` on Windows and
 * `--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED` under X11. A call that needs one the JVM wasn't started with
 * fails with an [IllegalStateException] naming it.
 */
public class DesktopWindow(private val window: JFrame) {
    private var savedStyle = 0L
    private var savedRect: WinRect? = null

    /** The window was maximized as it went fullscreen. */
    private var maximizedBefore = false

    /** The window covers its monitor ([setFullscreen]). */
    public var isFullscreen: Boolean = false
        private set

    /** Makes the window cover its monitor, or gives it back its earlier size, place and maximized state. */
    public fun setFullscreen(fullscreen: Boolean) {
        if (fullscreen == isFullscreen) return
        if (isWindows) setWin32Fullscreen(fullscreen) else {
            if (fullscreen) maximizedBefore = window.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH
            window.graphicsConfiguration.device.fullScreenWindow = if (fullscreen) window else null
            if (!fullscreen && maximizedBefore) window.extendedState = window.extendedState or Frame.MAXIMIZED_BOTH
        }
        isFullscreen = fullscreen
    }

    private fun setWin32Fullscreen(fullscreen: Boolean) {
        requireFlags()
        val frame = Peers.hwnd(window)
        if (fullscreen) {
            savedStyle = Win32Window.style(frame)
            savedRect = Win32Window.windowRect(frame)
            maximizedBefore = Win32Window.isZoomed(frame)
            val frameStyles = Win32Window.WS_CAPTION or Win32Window.WS_THICKFRAME or Win32Window.WS_SYSMENU or
                Win32Window.WS_MINIMIZEBOX or Win32Window.WS_MAXIMIZEBOX
            Win32Window.setStyle(frame, savedStyle and frameStyles.toLong().inv())
            Win32Window.setPos(frame, Win32Window.monitorRect(frame), Win32Window.SWP_FRAMECHANGED)
        } else {
            Win32Window.setStyle(frame, savedStyle)
            val rect = checkNotNull(savedRect)
            Win32Window.setPos(frame, rect, Win32Window.SWP_FRAMECHANGED)
            if (maximizedBefore) Win32Window.remaximize(frame, rect)
        }
    }

    public companion object {
        /**
         * The factor a Compose app's density takes on top of AWT's own scale, so the app draws at the desktop's scale
         * once: under X11 the part of `Xft.dpi` / 96 AWT leaves out ([composeScale]); 1 elsewhere.
         */
        public val uiScale: Float by lazy {
            val x11 = isX11
            val awt = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX
            composeScale(x11, if (x11) X11.xftScale() else null, awt)
        }

        /**
         * The factor on top of AWT's scale [awtScale]. Under X11 ([x11]) the desktop's scale is `Xft.dpi` / 96
         * ([xftScale]; KDE and GNOME set it to the whole scale, text scaling included), of which AWT may already apply a
         * part: JetBrains Runtime scales by a whole `Xft.dpi` / 96 or GNOME's scaling factor, times `GDK_SCALE` ×
         * `GDK_DPI_SCALE` (2 at 200 %, 1 at 150 %). Without `Xft.dpi`, AWT's scale alone. Under Wayland AWT draws at each
         * output's scale and on Windows at each monitor's: 1 there.
         */
        internal fun composeScale(x11: Boolean, xftScale: Double?, awtScale: Double): Float =
            if (x11 && xftScale != null) (xftScale / awtScale).toFloat() else 1f

        /**
         * Under X11, the class (`WM_CLASS`, its name and class both) of every window the app makes from now on is the
         * app's id the JVM was started with (`awt.app.id`: the desktop entry's id, which JetBrains Runtime gives a
         * Wayland window as its app id itself), not the main class's name AWT takes, so the desktop shows the windows as
         * the entry's app. Nothing without that id, under Wayland or elsewhere. Call on the AWT event thread before the
         * first window is made; takes `--add-opens` of `java.desktop/sun.awt.X11`.
         */
        public fun useAppId() {
            val id = System.getProperty("awt.app.id") ?: return
            // AWT names the class as its toolkit starts, which isX11 has done: after that.
            if (!isX11) return
            requireFlags()
            Class.forName("sun.awt.X11.XToolkit").getDeclaredField("awtAppClassName").apply { isAccessible = true }.set(null, id)
        }

        /**
         * Draws the system's chrome (title bar and frame) of every decorated window the process has and opens from now
         * on [dark] or light, as the app's theme is, whatever the OS's light or dark mode. A window opened later gets it
         * as its native window is made, before it first shows: on Windows DWM's dark or light frame; under X11 the hints
         * window managers draw their decorations from, KWin's colour scheme for the window (`_KDE_NET_WM_COLOR_SCHEME`,
         * Breeze Dark's or Breeze Light's) and GTK's variant (`_GTK_THEME_VARIANT`, Mutter's). A Wayland window keeps the
         * compositor's own. Call on the AWT event thread, first before the first window. Without the JVM flags it
         * needs, it fails with an [IllegalStateException] naming them, and changes nothing. A window that refuses it,
         * one already open as one made later, is reported to [log] and shows with the OS's chrome. Reaching the native
         * windows takes `--add-exports` of `java.desktop/sun.awt` and `java.desktop/sun.awt.windows` on Windows,
         * `--add-opens` of `java.desktop/sun.awt.X11` under X11.
         */
        public fun useChrome(dark: Boolean, log: DesktopLog = DesktopLog.SystemLogger) {
            if (!isWindows && !isX11) return
            requireFlags()
            if (chromeDark == dark) return
            val first = chromeDark == null
            chromeDark = dark
            chromeLog = log
            if (first) {
                Toolkit.getDefaultToolkit().addAWTEventListener({ event ->
                    val change = event as HierarchyEvent
                    val window = change.changed as? Window
                    val madeNative = change.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L
                    if (window != null && change.component === window && madeNative && window.isDisplayable && window.isDecorated) {
                        eachLogged(listOf(window), chromeLog, ::applyChrome)
                    }
                }, AWTEvent.HIERARCHY_EVENT_MASK)
            }
            eachLogged(Window.getWindows().filter { it.isDecorated && it.isDisplayable }, log, ::applyChrome)
        }

        /** Runs [apply] on each window; one that fails is logged to [log], keeps the system's chrome, and the rest go on. */
        internal fun <W> eachLogged(windows: Iterable<W>, log: DesktopLog, apply: (W) -> Unit) {
            for (window in windows) {
                try {
                    apply(window)
                } catch (e: RuntimeException) {
                    log.w(TAG, e) { "a window keeps the system's chrome" }
                } catch (e: ReflectiveOperationException) {
                    log.w(TAG, e) { "a window keeps the system's chrome" }
                }
            }
        }

        private fun applyChrome(window: Window) {
            val dark = chromeDark ?: return
            if (isWindows) Win32Window.useFrame(Peers.hwnd(window), dark)
            else Peers.withX11(window) { display, xWindow ->
                X11.setText(display, xWindow, KDE_COLOR_SCHEME, "STRING", if (dark) BREEZE_DARK else BREEZE_LIGHT)
                X11.setText(display, xWindow, GTK_THEME_VARIANT, "UTF8_STRING", if (dark) "dark" else "light")
            }
        }

        /** Whether [window]'s chrome is dark ([useChrome]), read back from the OS: DWM's frame, or both X hints. */
        internal fun hasDarkChrome(window: Window): Boolean =
            if (isWindows) Win32Window.hasDarkFrame(Peers.hwnd(window))
            else Peers.withX11(window) { display, xWindow ->
                X11.text(display, xWindow, KDE_COLOR_SCHEME) == BREEZE_DARK && X11.text(display, xWindow, GTK_THEME_VARIANT) == "dark"
            }

        /**
         * [window] as a desktop portal names a dialog's parent ([FileDialogs]' `portalParent`): `x11:<its X window>`
         * under X11, "" elsewhere (a Wayland window's handle has to be exported; the dialog then shows on its own).
         * Takes `--add-opens` of `java.desktop/sun.awt.X11` under X11.
         */
        public fun portalParent(window: Window): String {
            if (!isX11) return ""
            requireFlags()
            return "x11:" + Peers.withX11(window) { _, xWindow -> xWindow }.toString(16)
        }

        /**
         * The JVM flags the native windows take on Windows ([windows]) or under X11 ([x11]) that this JVM wasn't started
         * with: what `java.desktop` doesn't export or open to this library.
         */
        internal fun missingFlags(windows: Boolean, x11: Boolean): List<String> {
            val desktop = Window::class.java.module
            val library = DesktopWindow::class.java.module
            return buildList {
                if (!desktop.isExported("sun.awt", library)) add("--add-exports=java.desktop/sun.awt=ALL-UNNAMED")
                if (windows && !desktop.isExported("sun.awt.windows", library)) add("--add-exports=java.desktop/sun.awt.windows=ALL-UNNAMED")
                if (x11 && !desktop.isOpen("sun.awt.X11", library)) add("--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED")
            }
        }

        /** Fails with an [IllegalStateException] naming the flags this OS needs that the JVM wasn't started with. */
        private fun requireFlags() {
            val missing = missingFlags(isWindows, isX11)
            check(missing.isEmpty()) { "DesktopWindow reaches AWT's native windows: start the JVM with ${missing.joinToString(" ")}" }
        }

        /** The chrome's brightness ([useChrome]); null before the first call. */
        private var chromeDark: Boolean? = null

        /** Where the windows made after a [useChrome] call report a refusal: its log. */
        private var chromeLog: DesktopLog = DesktopLog.SystemLogger

        private const val TAG = "DesktopWindow"
        private const val KDE_COLOR_SCHEME = "_KDE_NET_WM_COLOR_SCHEME"
        private const val GTK_THEME_VARIANT = "_GTK_THEME_VARIANT"

        /** KWin reads the file itself: a path on the host (a Flatpak's own /usr is not), where KDE installs Breeze's schemes. */
        private const val BREEZE_DARK = "/usr/share/color-schemes/BreezeDark.colors"
        private const val BREEZE_LIGHT = "/usr/share/color-schemes/BreezeLight.colors"
        private val isWindows = System.getProperty("os.name").startsWith("Windows")

        /** AWT runs on X11 (XToolkit), not on JetBrains Runtime's Wayland toolkit. */
        private val isX11: Boolean by lazy {
            System.getProperty("os.name").startsWith("Linux") && Toolkit.getDefaultToolkit().javaClass.name == "sun.awt.X11.XToolkit"
        }

        private val Window.isDecorated get() = (this as? Frame)?.isUndecorated == false || (this as? Dialog)?.isUndecorated == false
    }
}

/**
 * The native windows behind AWT's peers, through the JDK's internal API (exported to the app by the JVM flags
 * [DesktopWindow] names): a window's HWND on Windows; under X11 its X window and AWT's own X connection, used under
 * AWT's lock so that requests about a window follow AWT's own creation of it.
 */
private object Peers {
    private val accessor = Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null)
    private val getPeer = Class.forName("sun.awt.AWTAccessor\$ComponentAccessor").getMethod("getPeer", Component::class.java)

    private fun peer(window: Window): Any = checkNotNull(getPeer.invoke(accessor, window)) { "window ${window.name} has no native window" }

    private val getHWnd by lazy { Class.forName("sun.awt.windows.WComponentPeer").getMethod("getHWnd") }

    fun hwnd(window: Window): Long = getHWnd.invoke(peer(window)) as Long

    private val getXWindow by lazy { Class.forName("sun.awt.X11.XBaseWindow").getMethod("getWindow") }
    private val getDisplay by lazy { Class.forName("sun.awt.X11.XToolkit").getMethod("getDisplay") }
    private val awtLock by lazy { Class.forName("sun.awt.SunToolkit").getMethod("awtLock") }
    private val awtUnlock by lazy { Class.forName("sun.awt.SunToolkit").getMethod("awtUnlock") }

    fun <T> withX11(window: Window, use: (display: Long, xWindow: Long) -> T): T {
        val xWindow = getXWindow.invoke(peer(window)) as Long
        awtLock.invoke(null)
        try {
            return use(getDisplay.invoke(null) as Long, xWindow)
        } finally {
            awtUnlock.invoke(null)
        }
    }
}
