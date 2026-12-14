// A panel's ComposeScene and its pointers are Compose's internal API, pinned with Compose (1.12.1); a panel's
// exceptionHandler is experimental.
@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package dev.edde746.touch

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import dev.edde746.desktop.DesktopLog
import java.awt.AWTEvent
import java.awt.Component
import java.awt.EventQueue
import java.awt.GraphicsConfiguration
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.lang.foreign.MemorySegment
import javax.swing.SwingUtilities

/**
 * Touch for Compose on JetBrains Runtime's Wayland toolkit (`sun.awt.wl.WLToolkit`), whose windows get no touch: the
 * toolkit never asks the compositor for it. [install] reads every seat's touch on the toolkit's own Wayland connection
 * and hands it to the panels' Compose scenes as touch pointers (`PointerType.Touch`), so taps, long presses, drags,
 * scrolling with its fling and multi-finger gestures work as on a touch screen elsewhere.
 *
 * A scene takes a pointer missing from an event as lifted and a new one as pressed, so each event it gets carries all
 * of its pointers down: a touch event a mouse button held too, and while a contact is down on a panel, the mouse events
 * of its window with a button down come through here with the contacts, and those of a mouse only hovering go nowhere
 * (an [EventQueue] of its own sees AWT's mouse events first).
 *
 * Reaching the toolkit takes the JVM flags `--add-exports=java.desktop/sun.awt=ALL-UNNAMED`,
 * `--add-exports=java.desktop/sun.awt.wl=ALL-UNNAMED` and `--enable-native-access=ALL-UNNAMED`; reaching a panel's
 * scene takes Compose Multiplatform 1.12's `ComposePanel` internals, by reflection. A JVM without any of them gets no
 * touch: the log says what it lacks, and the app runs on.
 */
public object WaylandTouch {
    private const val TAG = "WaylandTouch"
    private const val TOOLKIT = "sun.awt.wl.WLToolkit"

    /** The installed panels that are displayable: touch goes to them (AWT event thread). */
    private val panels = LinkedHashSet<ComposePanel>()
    private val router = TouchRouter(resolve = ::panelOn, surfaceOf = Jbr::surface, place = ::place)
    private var started = false
    private var disabled = false
    private var log: DesktopLog = DesktopLog.SystemLogger

    /**
     * Sends the touch on [panel]'s window to [panel]'s Compose content while the panel is displayable (until its
     * window is disposed or it leaves it). Under the Wayland toolkit only (nothing elsewhere: X11 and Windows give AWT
     * touch as mouse, which Compose takes already); the first call starts a daemon thread reading touch. A seat
     * without touch costs nothing. Call on the AWT event thread.
     *
     * Never throws: what the JVM lacks (above), the Wayland connection failing and any later failure to reach the
     * toolkit or a scene go to [log] (the first call's), and touch stays off from then on.
     */
    public fun install(panel: ComposePanel, log: DesktopLog = DesktopLog.SystemLogger) {
        if (!System.getProperty("os.name").startsWith("Linux") || Toolkit.getDefaultToolkit().javaClass.name != TOOLKIT) return
        if (disabled) return
        if (!started) {
            this.log = log
            val missing = missing()
            if (missing.isNotEmpty()) return disable(null, "this JVM lacks ${missing.joinToString("; ")}")
            try {
                val reader = TouchReader(
                    Jbr.display(), log,
                    deliver = { changes -> SwingUtilities.invokeLater { guarded { router.frame(changes).forEach(::perform) } } },
                    cancel = { pointers -> SwingUtilities.invokeLater { guarded { router.cancel(pointers).forEach(::perform) } } },
                )
                Thread(reader::run, "Wayland touch").apply { isDaemon = true }.start()
            } catch (e: Incompatible) {
                return disable(e.cause, "reaching the toolkit's Wayland connection failed")
            }
            Toolkit.getDefaultToolkit().systemEventQueue.push(MouseFirst)
            started = true
        }
        if (panel.getClientProperty(Registration) != null) return
        panel.putClientProperty(Registration, true)
        panel.addHierarchyListener(Registration)
        if (panel.isDisplayable) panels += panel
    }

    /** Keeps [panels] to the installed panels that are displayable; one that stops being so ends its touch. */
    private object Registration : HierarchyListener {
        override fun hierarchyChanged(event: HierarchyEvent) {
            if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() == 0L) return
            val panel = event.component as? ComposePanel ?: return
            if (panel.isDisplayable) {
                if (!disabled) panels += panel
            } else {
                panels -= panel
                guarded { router.drop(panel).forEach(::perform) }
            }
        }
    }

    /** What [install] needs that this JVM lacks: the flags, and the toolkit's and Compose's members it reaches. */
    private fun missing(): List<String> = buildList {
        val library = WaylandTouch::class.java.module
        val desktop = Window::class.java.module
        for (pkg in listOf("sun.awt", "sun.awt.wl")) {
            if (!desktop.isExported(pkg, library)) add("the JVM flag --add-exports=java.desktop/$pkg=ALL-UNNAMED")
        }
        if (!library.isNativeAccessEnabled) add("the JVM flag --enable-native-access=ALL-UNNAMED")
        for ((what, reach) in listOf(
            "JetBrains Runtime's Wayland toolkit (sun.awt.wl)" to Jbr::reach,
            "Compose Multiplatform 1.12's ComposePanel internals" to Compose::reach,
        )) {
            try {
                reach()
            } catch (e: Incompatible) {
                add("$what: ${e.cause}")
            }
        }
    }

    /** Touch goes off for good; [why] (and [cause]) to the log. */
    private fun disable(cause: Throwable?, why: String) {
        disabled = true
        panels.clear()
        log.write(DesktopLog.Level.WARN, TAG, "no touch screen input: $why", cause)
    }

    /** Runs [block] unless touch is off; a failure to reach the toolkit or a scene turns it off. */
    private inline fun guarded(block: () -> Unit) {
        if (disabled) return
        try {
            block()
        } catch (e: Incompatible) {
            disable(e.cause, "reaching the toolkit or a Compose scene failed")
        }
    }

    private fun panelOn(surface: Long): ComposePanel? = panels.firstOrNull { Jbr.surface(it) == surface }

    /**
     * A point of [panel]'s window surface, in surface units, in [panel]'s scene pixels: surface units times the
     * toolkit's scale are the surface's pixels, Compose's; the panel's origin in the window, in AWT units, times
     * AWT's scale (Compose's density) is in them too.
     */
    private fun place(panel: ComposePanel, x: Double, y: Double): Pair<Float, Float> {
        val window = SwingUtilities.getWindowAncestor(panel) ?: return x.toFloat() to y.toFloat()
        val scale = Jbr.displayScale(window.graphicsConfiguration)
        val origin = SwingUtilities.convertPoint(panel, 0, 0, window)
        val density = panel.graphicsConfiguration.defaultTransform.scaleX
        return (x * scale - origin.x * density).toFloat() to (y * scale - origin.y * density).toFloat()
    }

    private fun perform(routed: Routed<ComposePanel>) {
        when (routed) {
            is Routed.Cancel -> Compose.scene(routed.target)?.cancelPointerInput()
            is Routed.Send -> send(routed.target, routed.type.eventType, routed.pointers, routed.timeMillis)
        }
    }

    /** One event of [pointers] into [panel]'s scene; what Compose's handlers throw goes to the panel's exception handler. */
    private fun send(
        panel: ComposePanel,
        type: PointerEventType,
        pointers: List<RoutedPointer>,
        timeMillis: Long,
        modifiers: PointerKeyboardModifiers = PointerKeyboardModifiers(),
        scrollDelta: Offset = Offset.Zero,
        nativeEvent: Any? = null,
        button: PointerButton? = null,
    ) {
        val scene = Compose.scene(panel) ?: return
        val buttons = pointers.firstOrNull { it.mouse }?.buttons ?: 0
        val composePointers = pointers.map { it.scenePointer() }
        try {
            scene.sendPointerEvent(
                type, composePointers,
                PointerButtons(
                    isPrimaryPressed = buttons and PRIMARY != 0, isSecondaryPressed = buttons and SECONDARY != 0,
                    isTertiaryPressed = buttons and TERTIARY != 0, isBackPressed = buttons and BACK != 0, isForwardPressed = buttons and FORWARD != 0,
                ),
                modifiers, scrollDelta, timeMillis, nativeEvent, button,
            )
        } catch (t: Throwable) {
            panel.exceptionHandler?.onException(t) ?: throw t
        }
    }

    // A mouse's buttons down, as RoutedPointer.buttons holds them.
    private const val PRIMARY = 1
    private const val SECONDARY = 2
    private const val TERTIARY = 4
    private const val BACK = 8
    private const val FORWARD = 16

    /**
     * Sees AWT's mouse events before the components do: each one of an installed panel's window tells [router] where
     * the panel's mouse is, and while contacts are down on the panel the event is the router's: one with a button down
     * (or lifting the last) goes to the scene from here, with them, as Compose would send it; one of a hovering mouse
     * goes nowhere.
     */
    private object MouseFirst : EventQueue() {
        override fun dispatchEvent(event: AWTEvent) {
            if (event is MouseEvent && event.id != MouseEvent.MOUSE_CLICKED && !disabled && takes(event)) return
            super.dispatchEvent(event)
        }

        private fun takes(event: MouseEvent): Boolean {
            var taken = false
            guarded {
                // AWT posts a window's mouse events to the window, and hands them to the component under the pointer
                // only as it dispatches them: an event of a panel's window is the panel's.
                val source = event.component ?: return@guarded
                val panel = panels.firstOrNull { SwingUtilities.isDescendingFrom(it, source) || SwingUtilities.isDescendingFrom(source, it) }
                    ?: return@guarded
                val at = SwingUtilities.convertPoint(event.component, event.point, panel)
                val density = panel.graphicsConfiguration.defaultTransform.scaleX
                val buttons = buttons(event)
                val pointers = router.mouse(panel, (at.x * density).toFloat(), (at.y * density).toFloat(), buttons) ?: return@guarded
                taken = true
                if (pointers.isEmpty()) return@guarded
                val type = when (event.id) {
                    MouseEvent.MOUSE_PRESSED -> PointerEventType.Press
                    MouseEvent.MOUSE_RELEASED -> PointerEventType.Release
                    MouseEvent.MOUSE_ENTERED -> PointerEventType.Enter
                    MouseEvent.MOUSE_EXITED -> PointerEventType.Exit
                    MouseEvent.MOUSE_WHEEL -> PointerEventType.Scroll
                    else -> PointerEventType.Move
                }
                val rotation = (event as? MouseWheelEvent)?.preciseWheelRotation?.toFloat() ?: 0f
                val modifiers = PointerKeyboardModifiers(
                    isCtrlPressed = event.isControlDown, isMetaPressed = event.isMetaDown, isAltPressed = event.isAltDown,
                    isShiftPressed = event.isShiftDown, isAltGraphPressed = event.isAltGraphDown,
                )
                val button = when (event.button) {
                    MouseEvent.NOBUTTON -> null
                    MouseEvent.BUTTON2 -> PointerButton.Tertiary
                    MouseEvent.BUTTON3 -> PointerButton.Secondary
                    else -> PointerButton(event.button - 1)
                }
                send(
                    panel, type, pointers, event.`when`, modifiers,
                    scrollDelta = if (event.isShiftDown) Offset(rotation, 0f) else Offset(0f, rotation), nativeEvent = event, button = button,
                )
            }
            return taken
        }

        /** [event]'s buttons down after it, as [RoutedPointer.buttons] holds them. */
        private fun buttons(event: MouseEvent): Int {
            val down = event.modifiersEx
            var buttons = 0
            if (down and InputEvent.BUTTON1_DOWN_MASK != 0) buttons = buttons or PRIMARY
            if (down and InputEvent.BUTTON3_DOWN_MASK != 0) buttons = buttons or SECONDARY
            if (down and InputEvent.BUTTON2_DOWN_MASK != 0) buttons = buttons or TERTIARY
            if (MouseEvent.getMaskForButton(4).let { down and it != 0 }) buttons = buttons or BACK
            if (MouseEvent.getMaskForButton(5).let { down and it != 0 }) buttons = buttons or FORWARD
            return buttons
        }
    }

    /** A member of the toolkit's or Compose's internals this library reaches is missing or failed. */
    private class Incompatible(cause: Throwable) : RuntimeException(cause)

    /** [block], a reach into the toolkit's or Compose's internals: whatever it throws is an [Incompatible]. */
    private inline fun <R> reflect(block: () -> R): R = try {
        block()
    } catch (e: ReflectiveOperationException) {
        throw Incompatible(e)
    } catch (e: RuntimeException) {
        throw Incompatible(e)
    } catch (e: LinkageError) {
        throw Incompatible(e)
    }

    /** JetBrains Runtime's Wayland toolkit, through its internals (exported by the JVM flags above). */
    private object Jbr {
        private val accessor by lazy { Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null) }
        private val getPeer by lazy { Class.forName("sun.awt.AWTAccessor\$ComponentAccessor").getMethod("getPeer", Component::class.java) }
        private val getSurface by lazy { Class.forName("sun.awt.wl.WLComponentPeer").getMethod("getSurface") }
        private val getSurfacePtr by lazy { Class.forName("sun.awt.wl.WLSurface").getMethod("getWlSurfacePtr") }
        private val getDisplayScale by lazy { Class.forName("sun.awt.wl.WLGraphicsConfig").getMethod("getDisplayScale") }
        private val display by lazy { Class.forName("sun.awt.wl.WLDisplay").let { it.getMethod("getDisplayPtr") to it.getMethod("getInstance") } }

        fun reach(): Any = reflect { listOf(accessor, getPeer, getSurface, getSurfacePtr, getDisplayScale, display) }

        /** AWT's `wl_display`. */
        fun display(): MemorySegment = reflect { MemorySegment.ofAddress(display.first.invoke(display.second.invoke(null)) as Long) }

        /** The `wl_surface` of [panel]'s window, 0 while it has none (not showing). */
        fun surface(panel: ComposePanel): Long = reflect {
            val window = SwingUtilities.getWindowAncestor(panel) ?: return 0
            val peer = getPeer.invoke(accessor, window) ?: return 0
            val surface = getSurface.invoke(peer) ?: return 0
            getSurfacePtr.invoke(surface) as Long
        }

        /** Pixels per surface unit of the windows on [config]'s output. */
        fun displayScale(config: GraphicsConfiguration): Int = reflect { getDisplayScale.invoke(config) as Int }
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

        fun reach(): Any = reflect { listOf(container, mediator, getScene) }

        /** [panel]'s scene; null before the panel is displayable or after it stops being so. */
        fun scene(panel: ComposePanel): ComposeScene? = reflect {
            val container = container.get(panel) ?: return null
            getScene.invoke(null, mediator.get(container)) as ComposeScene
        }
    }
}

/** Compose's type of an event of this type. */
internal val RoutedType.eventType: PointerEventType
    get() = when (this) {
        RoutedType.Press -> PointerEventType.Press
        RoutedType.Move -> PointerEventType.Move
        RoutedType.Release -> PointerEventType.Release
        RoutedType.Exit -> PointerEventType.Exit
    }

/** This pointer as a Compose scene's. */
internal fun RoutedPointer.scenePointer(): ComposeScenePointer =
    ComposeScenePointer(PointerId(pointer), Offset(x, y), pressed, if (mouse) PointerType.Mouse else PointerType.Touch)
