package dev.edde746.focus

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusRequesterModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.requestFocus
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Focus on artwork: a ring just inside the edge of [shape], and the growth [FocusLook.artworkScale] asks for. Place it
 * before the element's focus target, as each of these.
 */
public fun Modifier.focusRing(shape: Shape = RoundedCornerShape(12.dp)): Modifier = this then FocusIndicationElement(shape, FocusStyle.ARTWORK)

/** [focusRing] on artwork inside a larger focus target (an avatar in a clickable tile), drawn while that is [focused]. */
public fun Modifier.focusRing(shape: Shape, focused: Boolean): Modifier = this then FocusIndicationElement(shape, FocusStyle.ARTWORK, focused)

/**
 * Focus on a control that turns a focused fill of its own: the growth [FocusLook.controlScale] asks for, unless not
 * [grows] (a row of a list), and with [ring] (a button resting in its focused fill) a ring just outside it.
 */
public fun Modifier.focusGrowth(shape: Shape, ring: Boolean = false, grows: Boolean = true): Modifier =
    this then FocusIndicationElement(shape, if (ring) FocusStyle.CONTROL_RING else FocusStyle.CONTROL, grows = grows)

/**
 * Focus on a control that draws nothing past its bounds (a chip): a ring inside its edge, in
 * [FocusLook.insetRingColor].
 */
public fun Modifier.focusInset(shape: Shape): Modifier = this then FocusIndicationElement(shape, FocusStyle.CONTROL_INSET, grows = false)

/**
 * How focus looks, where it shows ([isFocusVisible]).
 *
 * @param ringColor where the ring around artwork or a control takes its colour, read where it is drawn: a theme's
 *   content colour, so the ring follows what it sits on.
 * @param artworkScale how much focused artwork grows; 1: it doesn't.
 * @param controlScale how much a focused control grows; 1: it doesn't.
 * @param insetRingColor the ring's colour inside a control: the content colour of the fill a focused control takes.
 * @param animate whether elements grow over a few frames; false: at once (reduced motion, a slow device).
 */
@Immutable
public class FocusLook(
    public val ringColor: CompositionLocal<Color>,
    public val ring: Dp = 2.dp,
    public val artworkScale: Float = 1f,
    public val controlScale: Float = 1f,
    public val insetRingColor: Color = Color.White,
    public val animate: Boolean = true,
) {
    /** How far focus reaches past an element's bounds: the room to keep to its neighbours or a clipping ancestor. */
    public val reach: Dp
        get() {
            val artwork = if (artworkScale > 1f) MaxFocusGrowth else 0.dp
            val control = (if (controlScale > 1f) MaxFocusGrowth else 0.dp) + RingGap + ring
            return maxOf(artwork, control)
        }

    override fun equals(other: Any?): Boolean =
        other is FocusLook && ring == other.ring && artworkScale == other.artworkScale && controlScale == other.controlScale &&
            ringColor == other.ringColor && insetRingColor == other.insetRingColor && animate == other.animate

    override fun hashCode(): Int {
        var result = ring.hashCode()
        result = 31 * result + artworkScale.hashCode()
        result = 31 * result + controlScale.hashCode()
        result = 31 * result + ringColor.hashCode()
        result = 31 * result + insetRingColor.hashCode()
        result = 31 * result + animate.hashCode()
        return result
    }

    override fun toString(): String =
        "FocusLook(ring=$ring, artworkScale=$artworkScale, controlScale=$controlScale, insetRingColor=$insetRingColor, animate=$animate)"
}

private val BlackRing = compositionLocalOf { Color.Black }

/** The window's [FocusLook]. Where the app provides none: a black ring, and nothing grows. */
public val LocalFocusLook: ProvidableCompositionLocal<FocusLook> = compositionLocalOf { FocusLook(BlackRing) }

private enum class FocusStyle { ARTWORK, CONTROL, CONTROL_RING, CONTROL_INSET }

private fun FocusLook.scaleOf(style: FocusStyle): Float = if (style == FocusStyle.ARTWORK) artworkScale else controlScale

/** The most a focused element grows on each side: a wide row grown by the whole scale would swell over its neighbours. */
private val MaxFocusGrowth = 8.dp

private val RingGap = 2.dp

/** [external]: whether the focus target this follows, elsewhere, has focus; null: its own. */
private data class FocusIndicationElement(
    val shape: Shape,
    val style: FocusStyle,
    val external: Boolean? = null,
    val grows: Boolean = true,
) : ModifierNodeElement<FocusIndicationNode>() {
    override fun create() = FocusIndicationNode(shape, style, external, grows)

    override fun update(node: FocusIndicationNode) {
        node.shape = shape
        node.style = style
        node.external = external
        node.grows = grows
        node.retarget(snap = false)
        node.invalidateDraw()
    }
}

private class FocusIndicationNode(var shape: Shape, var style: FocusStyle, var external: Boolean?, var grows: Boolean) :
    Modifier.Node(),
    FocusEventModifierNode,
    DrawModifierNode,
    ObserverModifierNode,
    CompositionLocalConsumerModifierNode {
    private var ownFocus = false
    private val focused: Boolean get() = external ?: ownFocus

    private lateinit var look: FocusLook

    private val grown = Animatable(0f)

    // What [grown] was last asked for: its own targetValue changes only once the animation's coroutine runs.
    private var target = 0f
    private var growing: Job? = null

    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.isFocused == ownFocus) return
        ownFocus = focusState.isFocused
        if (!isAttached) return
        invalidateDraw()
        retarget(snap = false)
    }

    override fun onAttach() {
        observeLook()
        retarget(snap = true)
    }

    override fun onObservedReadsChanged() {
        observeLook()
        retarget(snap = false)
    }

    private fun observeLook() = observeReads { look = currentValueOf(LocalFocusLook) }

    /** Grows or shrinks to what focus and the look ask now, at once where [snap] or the look doesn't animate. */
    fun retarget(snap: Boolean) {
        if (!isAttached) return
        val asked = if (focused && grows && look.scaleOf(style) > 1f) 1f else 0f
        val jump = snap || !look.animate
        if (target == asked && (!jump || grown.value == asked)) return
        target = asked
        growing?.cancel()
        growing = coroutineScope.launch {
            if (jump) grown.snapTo(asked) else grown.animateTo(asked, tween(durationMillis = 120))
        }
    }

    // The scale is drawn, not laid out, in no layer: it would cull what is drawn outside the bounds.
    override fun ContentDrawScope.draw() {
        val look = currentValueOf(LocalFocusLook)
        val visible = focusShown()
        val scale = look.scaleOf(style)
        val growth = if (visible && grows && scale > 1f) min(scale - 1f, 2 * MaxFocusGrowth.toPx() / max(size.width, size.height)) else 0f
        scale(1f + growth * grown.value) {
            this@draw.drawContent()
            if (!focused || style == FocusStyle.CONTROL || !visible) return@scale
            val width = look.ring.toPx()
            val offset = when (style) {
                FocusStyle.ARTWORK -> -width / 2
                FocusStyle.CONTROL_INSET -> -(RingGap.toPx() + width / 2)
                else -> RingGap.toPx() + width / 2
            }
            translate(-offset, -offset) {
                val outline = shape.createOutline(Size(size.width + 2 * offset, size.height + 2 * offset), layoutDirection, this)
                val color = if (style == FocusStyle.CONTROL_INSET) look.insetRingColor else currentValueOf(look.ringColor)
                drawOutline(outline, color, style = Stroke(width))
            }
        }
    }
}

/**
 * Remembers which element of a screen had focus, by the screen's own stable keys ([rememberFocus]), so it gets focus
 * back when the user returns, also after the screen has left composition (it is saveable).
 */
@Stable
public class FocusMemory internal constructor(initial: String?) {
    /** The key of the element that had focus last. */
    public var lastFocused: String? = initial
        private set

    /** The key of the element that has focus now, if one of this memory's has it. */
    public val focusedKey: String? get() = focused?.key

    /**
     * Whether focus is where the screen put it itself ([RestoreFocus]'s fallback, [place]) and the user hasn't moved
     * it, pressed, touched or scrolled since: focus the screen may still move as its content arrives.
     */
    public val focusPlaced: Boolean get() = placed && focused != null

    private var placed = false

    // The element that has focus, and the one that had it last, while attached.
    private var focused: FocusKeyNode? = null
    private var last: FocusKeyNode? = null

    private val elements = HashMap<String, MutableList<FocusKeyNode>>()

    internal var screen: ScreenFocus? = null

    internal var fallback: String? = null

    internal var remembered: (String) -> Boolean = { true }

    /**
     * Ends the placement ([focusPlaced]), as the memory does itself when the user moves focus or uses the pointer: call
     * it for input it can't see, such as typing into a field.
     */
    public fun endPlacement() {
        placed = false
    }

    /** Moves focus to the element under [key]; false when there is none, or it can't take focus. */
    public fun focus(key: String): Boolean = elements[key]?.any { it.requestFocus() } == true

    /**
     * [focus] as the screen's own choice ([focusPlaced]). It moves focus back if the user moved it away, so stop
     * calling it once the user acts. False, and nothing changes, where the element can't take focus.
     */
    public fun place(key: String): Boolean {
        if (!focus(key)) return false
        placed = focusedKey == key
        return true
    }

    /** Moves focus to the remembered element, else places it on [fallback]; true if it moved. */
    public fun restore(fallback: String? = null): Boolean =
        lastFocused?.takeIf(remembered)?.let(::focus) == true || (fallback != null && place(fallback))

    internal fun attach(node: FocusKeyNode) {
        elements.getOrPut(node.key) { ArrayList(1) } += node
    }

    internal fun detach(node: FocusKeyNode) {
        val left = elements[node.key] ?: return
        left -= node
        if (left.isEmpty()) elements -= node.key
        focusChanged(node, false)
        if (last === node) last = null
    }

    internal fun focusChanged(node: FocusKeyNode, now: Boolean) {
        if (now) {
            if (focused !== node) placed = false
            focused = node
            last = node
            lastFocused = node.key
            screen?.memory = this
        } else if (focused === node) {
            focused = null
            placed = false
        }
    }

    /** [node]'s key changes in place (a chip keyed by its value): what is known of the element follows it. */
    internal fun rename(node: FocusKeyNode, key: String) {
        val wasFocused = focused === node
        val wasPlaced = placed
        val wasLast = last === node
        detach(node)
        node.key = key
        attach(node)
        if (wasLast) {
            last = node
            lastFocused = key
        }
        if (wasFocused) {
            focused = node
            placed = wasPlaced
        }
    }

    internal companion object {
        val saver = Saver<FocusMemory, String>(save = { it.lastFocused ?: "" }, restore = { FocusMemory(it.ifEmpty { null }) })
    }
}

/**
 * A screen's [FocusMemory]. While it is composed, an overlay opened from one of its elements gives focus back to that
 * element, or once it is gone to the control nearest its place, else to [RestoreFocus]'s fallback. Focus that drops on
 * its screen goes to the element it remembers, else to the fallback ([ScreenFocus]).
 */
@Composable
public fun rememberFocusMemory(): FocusMemory {
    val memory = rememberSaveable(saver = FocusMemory.saver) { FocusMemory(null) }
    val host = LocalFocusHost.current
    val screen = LocalScreenFocus.current
    DisposableEffect(host, screen, memory) {
        host?.memories?.add(memory)
        memory.screen = screen
        // Also before one of its elements has had focus: a screen popped back to finds the element it remembers.
        if (screen != null && screen.memory == null) screen.memory = memory
        onDispose {
            host?.memories?.remove(memory)
            memory.screen = null
            if (screen?.memory === memory) screen.memory = null
        }
    }
    return memory
}

/**
 * Makes this element's focus part of [memory] under [key]. Place it before the element's focus target. [requester]: the
 * element's own, where the screen points at it elsewhere too.
 */
public fun Modifier.rememberFocus(memory: FocusMemory, key: String, requester: FocusRequester? = null): Modifier =
    (if (requester != null) focusRequester(requester) else this) then FocusKeyElement(memory, key)

private data class FocusKeyElement(val memory: FocusMemory, val key: String) : ModifierNodeElement<FocusKeyNode>() {
    override fun create() = FocusKeyNode(memory, key)

    override fun update(node: FocusKeyNode) = node.update(memory, key)
}

internal class FocusKeyNode(private var memory: FocusMemory, var key: String) :
    Modifier.Node(),
    FocusEventModifierNode,
    FocusRequesterModifierNode {
    private var focused = false

    override fun onAttach() = memory.attach(this)

    override fun onDetach() {
        memory.detach(this)
        focused = false
    }

    override fun onFocusEvent(focusState: FocusState) {
        if (focused == focusState.isFocused) return
        focused = focusState.isFocused
        memory.focusChanged(this, focused)
    }

    fun update(memory: FocusMemory, key: String) {
        if (!isAttached) {
            this.memory = memory
            this.key = key
        } else if (memory === this.memory) {
            if (key != this.key) memory.rename(this, key)
        } else {
            this.memory.detach(this)
            this.memory = memory
            this.key = key
            memory.attach(this)
            if (focused) memory.focusChanged(this, true)
        }
    }
}

/**
 * A request for focus the user didn't make, asked once a frame until it takes. It ends once its screen leaves view, the
 * input mode changes, another [FocusLayer] comes to own focus (even for a moment), a key takes focus out of its screen,
 * or the user's input leaves focus on an element of its own ([onElement]).
 */
private class GuardedRequest(
    private val host: FocusHost?,
    private val layer: FocusLayerState?,
    private val screen: ScreenFocus?,
    private val inputMode: InputModeManager,
    private val onElement: () -> Boolean,
) {
    val touch: Boolean get() = inputMode.inputMode == InputMode.Touch

    /**
     * [exits]: the screen's [ScreenFocus.keyExits] the request counts from. [strict]: any input of the user's ends it.
     */
    suspend fun ask(exits: Int?, frames: Int = FOCUS_RETRY_FRAMES, strict: Boolean = false, request: () -> Boolean) {
        val startedInTouch = touch
        val inputs = host?.appFocus?.inputs
        val ownerships = host?.ownerships
        fun allowed(): Boolean {
            if (screen?.onView?.invoke() == false || touch != startedInTouch) return false
            if (host != null && (host.topLayer() !== layer || host.ownerships != ownerships)) return false
            val untouched = host?.appFocus?.inputs == inputs
            if (strict && !untouched) return false
            // Focus the platform gave an element (the window's first) is the screen's to move.
            if (onElement()) return !strict && untouched
            return screen == null || screen.focused || screen.keyExits == exits
        }
        repeat(frames) {
            withFrameNanos { }
            if (!allowed() || request()) return
        }
    }
}

/**
 * Gives a screen (or an overlay's list) focus: to the element [memory] remembers, unless not [remembered] now, else to
 * [fallback]. It asks each time the screen comes on view ([ScreenFocus.onView]) with its content [ready], for about two
 * seconds, as lazy items take a few frames to compose; and again as touch mode ends with nothing of the screen focused.
 *
 * It never takes focus from an overlay ([FocusLayer]) or from the user: not where a key has taken focus out of the
 * screen meanwhile, or to one of its elements. In touch mode it leaves a screen the user returns to alone; a desktop's
 * holds focus itself then, unseen, for the first arrow key. On the desktop, focus that is on an element as touch mode
 * ends stays there.
 *
 * While focus is where the screen placed it ([FocusMemory.focusPlaced]) it follows a changed [fallback].
 */
@Composable
public fun RestoreFocus(memory: FocusMemory, ready: Boolean, fallback: String?, remembered: (String) -> Boolean = { true }) {
    val currentFallback by rememberUpdatedState(fallback)
    SideEffect {
        memory.fallback = fallback
        memory.remembered = remembered
    }
    val inputMode = LocalInputModeManager.current
    val host = LocalFocusHost.current
    val layer = LocalFocusLayer.current
    val screen = LocalScreenFocus.current
    val desktop = LocalDesktopApp.current
    val onView by remember(screen) { derivedStateOf { screen?.onView?.invoke() != false } }
    val exitsOnView = remember(screen, onView) { screen?.keyExits }
    HoldsFocusOnView(screen, onView)
    LaunchedEffect(screen, ready && onView) {
        if (!ready || !onView) return@LaunchedEffect
        val guarded = GuardedRequest(host, layer, screen, inputMode) { screen?.onElement ?: (memory.focusedKey != null) }

        suspend fun restore(exits: Int?, afterTouch: Boolean) {
            var again = false
            // In Android's touch mode clickable elements can't take focus, however often they are asked.
            guarded.ask(exits, if (guarded.touch && !desktop) 1 else FOCUS_RETRY_FRAMES, strict = afterTouch) {
                // The content's focus restorer can redirect the first request coming into it: ask once more.
                memory.restore(currentFallback) && (memory.focusedKey != null || again).also { again = true }
            }
        }

        // As the last touch began: the keys that had taken focus out of the screen, and whether focus was outside it.
        var exits = exitsOnView
        var elsewhere = false
        var first = true
        snapshotFlow { guarded.touch }.collectLatest { touch ->
            val focusedHere = screen?.focused ?: (memory.focusedKey != null)
            when {
                first -> {
                    first = false
                    if (!touch || memory.lastFocused == null) restore(exitsOnView, afterTouch = false)
                    else if (desktop && screen != null) holdAfterClick(host, screen, inputMode)
                }
                touch -> {
                    exits = screen?.keyExits
                    elsewhere = host?.appFocus?.onElement == true && !focusedHere
                }
                else -> {
                    val kept = desktop && host?.appFocus?.keptThroughTouch == true
                    if (!elsewhere && !focusedHere && !kept) restore(exits, afterTouch = true)
                }
            }
        }
    }
    LaunchedEffect(fallback) {
        val placed = memory.focusedKey
        if (fallback == null || !memory.focusPlaced || placed == fallback) return@LaunchedEffect
        // The new fallback may compose with the next measure (a list's new first row).
        repeat(FOCUS_RETRY_FRAMES) {
            withFrameNanos { }
            if (!memory.focusPlaced || memory.focusedKey != placed || memory.place(fallback)) return@LaunchedEffect
        }
    }
}

/** For the first arrow key after a click: [screen] holds focus, once the screen it came back from has let it go. */
private suspend fun holdAfterClick(host: FocusHost?, screen: ScreenFocus, inputMode: InputModeManager) {
    repeat(FOCUS_RETRY_FRAMES) {
        withFrameNanos { }
        if (screen.focused || inputMode.inputMode != InputMode.Touch) return
        if (host?.appFocus?.held != true) {
            screen.hold()
            return
        }
    }
}

/**
 * A screen that comes on view while another has focus holds focus itself until its content is there: the covered
 * screen's element leaving would drop it, and Android hands that to the navigation.
 */
@Composable
private fun HoldsFocusOnView(screen: ScreenFocus?, onView: Boolean) {
    val inputMode = LocalInputModeManager.current
    val host = LocalFocusHost.current
    LaunchedEffect(screen, onView) {
        if (!onView || screen == null || inputMode.inputMode == InputMode.Touch) return@LaunchedEffect
        if (host?.screens?.any { it !== screen && it.focused } == true) screen.hold()
    }
}

/**
 * Once per [key], when [ready], moves focus into the group [requester] is on: for a pane that replaces the element that
 * had focus. It gives way to the user and to overlays as [RestoreFocus] does. Not in touch mode.
 */
@Composable
public fun FocusInto(requester: FocusRequester, key: Any?, ready: Boolean = true) {
    val inputMode = LocalInputModeManager.current
    val host = LocalFocusHost.current
    val layer = LocalFocusLayer.current
    val screen = LocalScreenFocus.current
    val onView by remember(screen) { derivedStateOf { screen?.onView?.invoke() != false } }
    val exits = remember(screen, key) { screen?.keyExits }
    HoldsFocusOnView(screen, onView)
    LaunchedEffect(key, ready) {
        val guarded = GuardedRequest(host, layer, screen, inputMode) { screen?.onElement ?: (host?.appFocus?.onElement == true) }
        if (ready && !guarded.touch) guarded.ask(exits) { requester.requestFocus() }
    }
}

/**
 * A focus group that focus enters, asked for or moved to, only while [open]: a screen of the back stack while it is the
 * one the user sees.
 */
public fun Modifier.focusGate(open: () -> Boolean): Modifier =
    focusProperties { onEnter = { if (!open()) cancelFocusChange() } }.focusGroup()

internal val DirectionalMoves = setOf(FocusDirection.Left, FocusDirection.Right, FocusDirection.Up, FocusDirection.Down)

/**
 * Makes this element a focus group that an arrow key's or a D-pad's move enters on the element that had focus in it
 * last, else on [entry]'s, else on Compose's pick: the element nearest the move, which follows text wrap and label
 * widths. Other requests, and Tab, go where they would.
 */
@Composable
public fun Modifier.focusEntry(entry: FocusRequester?): Modifier = focusEntry { entry?.requestFocus() == true }

/** [focusEntry] whose entry is [memory]'s element under [key]. */
@Composable
public fun Modifier.focusEntry(memory: FocusMemory, key: String?): Modifier = focusEntry { key != null && memory.focus(key) }

@Composable
private fun Modifier.focusEntry(enter: () -> Boolean): Modifier {
    val group = remember { FocusRequester() }
    val current by rememberUpdatedState(enter)
    return focusRequester(group).focusProperties {
        onExit = { group.saveFocusedChild() }
        onEnter = { if (requestedFocusDirection in DirectionalMoves && !group.restoreFocusedChild()) current() }
    }.focusGroup()
}

/** How many frames focus is asked for while what should take it may not be composed yet: about two seconds. */
internal const val FOCUS_RETRY_FRAMES = 120
