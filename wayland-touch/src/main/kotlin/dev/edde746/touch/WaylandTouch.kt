// A panel's ComposeScene and its pointers are Compose's internal API, pinned with Compose (1.12.1).
@file:OptIn(InternalComposeUiApi::class)

package dev.edde746.touch

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import dev.edde746.desktop.DesktopLog
import java.awt.Component
import java.awt.GraphicsConfiguration
import java.awt.Toolkit
import java.awt.Window
import java.lang.foreign.MemorySegment
import javax.swing.SwingUtilities

/**
 * Touch for Compose on JetBrains Runtime's Wayland toolkit (`sun.awt.wl.WLToolkit`), whose windows get no touch: the
 * toolkit never asks the compositor for it. [install] reads every seat's touch on the toolkit's own Wayland connection
 * and hands it to the panels' Compose scenes as touch pointers (`PointerType.Touch`), so taps, long presses, drags,
 * scrolling with its fling and multi-finger gestures work as on a touch screen elsewhere.
 *
 * Reaching the toolkit takes the JVM flags `--add-exports=java.desktop/sun.awt=ALL-UNNAMED`,
 * `--add-exports=java.desktop/sun.awt.wl=ALL-UNNAMED` and `--enable-native-access=ALL-UNNAMED`; reaching a panel's
 * scene takes Compose Multiplatform 1.12's `ComposePanel` internals, by reflection. Both are checked by [install].
 */
public object WaylandTouch {
    /** The panels touch goes to (AWT event thread). */
    private val panels = ArrayList<ComposePanel>()
    private var started = false

    /**
     * Sends the touch on [panel]'s window to [panel]'s Compose content, from now on, while the window shows. Under
     * the Wayland toolkit only (nothing elsewhere: X11 and Windows give AWT touch as mouse, which Compose takes
     * already); the first call starts a daemon thread reading touch, which [log] hears from if the Wayland connection
     * fails. A seat without touch costs nothing. Call on the AWT event thread. Throws an [IllegalStateException]
     * naming what the JVM lacks (above), and changes nothing then.
     */
    public fun install(panel: ComposePanel, log: DesktopLog = DesktopLog.SystemLogger) {
        if (!System.getProperty("os.name").startsWith("Linux") || Toolkit.getDefaultToolkit().javaClass.name != TOOLKIT) return
        val missing = missing()
        check(missing.isEmpty()) { "Wayland touch can't run on this JVM; it needs ${missing.joinToString("; ")}" }
        if (panel !in panels) panels += panel
        if (started) return
        started = true
        val display = Jbr.display()
        val reader = TouchReader(display, log, { events -> SwingUtilities.invokeLater { events.forEach(::send) } }) { surfaces ->
            SwingUtilities.invokeLater { surfaces.forEach { surface -> panelOn(surface)?.let { Compose.scene(it)?.cancelPointerInput() } } }
        }
        Thread(reader::run, "Wayland touch").apply { isDaemon = true }.start()
    }

    /**
     * What [install] needs that this JVM lacks: the flags, and the toolkit's and Compose's members it reaches. Reads
     * classes and members only.
     */
    private fun missing(): List<String> = buildList {
        val library = WaylandTouch::class.java.module
        val desktop = Window::class.java.module
        for (pkg in listOf("sun.awt", "sun.awt.wl")) {
            if (!desktop.isExported(pkg, library)) add("the JVM flag --add-exports=java.desktop/$pkg=ALL-UNNAMED")
        }
        if (!library.isNativeAccessEnabled) add("the JVM flag --enable-native-access=ALL-UNNAMED")
        for ((what, reach) in listOf<Pair<String, () -> Any>>(
            "JetBrains Runtime's Wayland toolkit (sun.awt.wl)" to Jbr::reach,
            "Compose Multiplatform 1.12's ComposePanel internals" to Compose::reach,
        )) {
            try {
                reach()
            } catch (e: ReflectiveOperationException) {
                add("$what: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    private fun panelOn(surface: Long): ComposePanel? = panels.firstOrNull { Jbr.surface(it) == surface }

    /** [event] into the Compose scene of the panel whose window's surface it is on (AWT event thread). */
    private fun send(event: TouchEvent) {
        val panel = panelOn(event.surface) ?: return
        val scene = Compose.scene(panel) ?: return
        val window = SwingUtilities.getWindowAncestor(panel) ?: return
        // Surface units times the toolkit's scale are the surface's pixels, Compose's: the panel's origin in the window,
        // in AWT units, times Compose's density is in them too.
        val scale = Jbr.displayScale(window.graphicsConfiguration)
        val origin = SwingUtilities.convertPoint(panel, 0, 0, window)
        val density = scene.density.density
        val pointers = event.pointers.map {
            val position = Offset((it.x * scale - origin.x * density).toFloat(), (it.y * scale - origin.y * density).toFloat())
            ComposeScenePointer(PointerId(it.pointer), position, it.pressed, PointerType.Touch)
        }
        val type = when (event.action) {
            TouchAction.Press -> PointerEventType.Press
            TouchAction.Move -> PointerEventType.Move
            TouchAction.Release -> PointerEventType.Release
        }
        scene.sendPointerEvent(type, pointers, timeMillis = event.timeMillis)
    }

    private const val TOOLKIT = "sun.awt.wl.WLToolkit"

    /** JetBrains Runtime's Wayland toolkit, through its internals (exported by the JVM flags above). */
    private object Jbr {
        private val accessor by lazy { Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null) }
        private val getPeer by lazy { Class.forName("sun.awt.AWTAccessor\$ComponentAccessor").getMethod("getPeer", Component::class.java) }
        private val getSurface by lazy { Class.forName("sun.awt.wl.WLComponentPeer").getMethod("getSurface") }
        private val getSurfacePtr by lazy { Class.forName("sun.awt.wl.WLSurface").getMethod("getWlSurfacePtr") }
        private val getDisplayScale by lazy { Class.forName("sun.awt.wl.WLGraphicsConfig").getMethod("getDisplayScale") }
        private val display by lazy { Class.forName("sun.awt.wl.WLDisplay").let { it.getMethod("getDisplayPtr") to it.getMethod("getInstance") } }

        fun reach(): Any = listOf(accessor, getPeer, getSurface, getSurfacePtr, getDisplayScale, display)

        /** AWT's `wl_display`. */
        fun display(): MemorySegment = MemorySegment.ofAddress(display.first.invoke(display.second.invoke(null)) as Long)

        /** The `wl_surface` of [panel]'s window, 0 while it has none (not showing). */
        fun surface(panel: ComposePanel): Long {
            val window = SwingUtilities.getWindowAncestor(panel) ?: return 0
            val peer = getPeer.invoke(accessor, window) ?: return 0
            val surface = getSurface.invoke(peer) ?: return 0
            return getSurfacePtr.invoke(surface) as Long
        }

        /** Pixels per surface unit of the windows on [config]'s output. */
        fun displayScale(config: GraphicsConfiguration): Int = getDisplayScale.invoke(config) as Int
    }

    /** A [ComposePanel]'s scene, which the panel keeps to itself: its container's mediator's. */
    private object Compose {
        private val container by lazy { ComposePanel::class.java.getDeclaredField("_composeContainer").apply { isAccessible = true } }
        private val mediator by lazy {
            Class.forName("androidx.compose.ui.scene.ComposeContainer").getDeclaredField("mediator").apply { isAccessible = true }
        }
        private val getScene by lazy {
            val mediatorClass = Class.forName("androidx.compose.ui.scene.ComposeSceneMediator")
            mediatorClass.getMethod("access\$getScene", mediatorClass)
        }

        fun reach(): Any = listOf(container, mediator, getScene)

        /** [panel]'s scene; null before the panel is shown or after it's disposed. */
        fun scene(panel: ComposePanel): ComposeScene? {
            val container = container.get(panel) ?: return null
            return getScene.invoke(null, mediator.get(container)) as ComposeScene
        }
    }
}
