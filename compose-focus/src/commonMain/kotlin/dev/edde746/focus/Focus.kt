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
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.InputMode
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * Focus on artwork (posters, thumbnails, avatars) for keyboard, D-pad and remote users: a ring drawn exactly on the
 * element's own [shape] (inside its bounds, no gap), [FocusLook.ring] wide, and where artwork grows a scale-up
 * ([FocusLook.artworkScale]). Place it before the element's focus target (`clickable`, `focusable`) so it sees that
 * target's focus. Keep the element's ancestors from clipping the growth ([FocusLook.reach]; lists pad their content for
 * it). Drawn only while focus shows ([isFocusVisible]): not after a tap (Android's touch mode) or a mouse click.
 */
public fun Modifier.focusRing(shape: Shape = RoundedCornerShape(12.dp)): Modifier = this then FocusIndicationElement(shape, FocusStyle.ARTWORK)

/**
 * [focusRing] on artwork inside a larger focus target (an avatar in a clickable tile): drawn while [focused], the
 * target's focus (from its interaction source).
 */
public fun Modifier.focusRing(shape: Shape, focused: Boolean): Modifier = this then FocusIndicationElement(shape, FocusStyle.ARTWORK, focused)

/**
 * Focus on a control (a button or a row) whose own fill shows focus (it turns a focused fill of its own): where controls
 * grow a scale-up ([FocusLook.controlScale], by at most [MaxFocusGrowth] on each side) unless [grows] is false (a row of
 * a list). With [ring] (a control whose resting fill already is the focused fill: a primary button) a ring just outside
 * the element marks focus as well, in [FocusLook.ringColor]. Chips keep their size instead ([focusInset]). Place it
 * before the focus target.
 */
public fun Modifier.focusGrowth(shape: Shape, ring: Boolean = false, grows: Boolean = true): Modifier =
    this then FocusIndicationElement(shape, if (ring) FocusStyle.CONTROL_RING else FocusStyle.CONTROL, grows = grows)

/**
 * Focus on a control that keeps its size and draws nothing past its bounds (a chip in a row of chips, which keeps one
 * height): no scale, and a ring inside its edge, [RingGap] in, in [FocusLook.insetRingColor], the content colour of the
 * fill the control shows focus in, so the ring reads on it, also on a control resting in that fill (a selected chip).
 * Place it before the focus target.
 */
public fun Modifier.focusInset(shape: Shape): Modifier = this then FocusIndicationElement(shape, FocusStyle.CONTROL_INSET, grows = false)

/**
 * How focus looks ([focusRing], [focusGrowth], [focusInset]) in the window at hand ([LocalFocusLook]). Artwork and
 * controls grow on their own: a look can grow artwork and leave controls at their size, or the other way round. A look
 * provided anew while an element has focus (the window turned into a 10-foot view, motion reduced) applies to that
 * element at once.
 *
 * @param ring the width of the focus ring.
 * @param artworkScale how much focused artwork grows ([focusRing]); 1: it doesn't.
 * @param controlScale how much a focused control grows ([focusGrowth]); 1: it doesn't. A 10-foot view (a TV) grows
 *   focus; a phone, a tablet or a desktop window doesn't.
 * @param ringColor where the ring around artwork or a control takes its colour, read where it is drawn: a theme's
 *   content colour, so the ring follows what it sits on (white over a video).
 * @param insetRingColor the colour of the ring inside a control ([focusInset]): the content colour of the fill a
 *   focused control takes.
 * @param animate whether an element grows and shrinks over a few frames as focus comes and goes; false (the user asked
 *   for reduced motion, or a device too slow to draw each frame) jumps to the grown size at once.
 */
@Immutable
public class FocusLook(
    public val ring: Dp = 2.dp,
    public val artworkScale: Float = 1f,
    public val controlScale: Float = 1f,
    public val ringColor: CompositionLocal<Color> = LocalFocusRingColor,
    public val insetRingColor: Color = Color.White,
    public val animate: Boolean = true,
) {
    /**
     * How far a focused element's indication reaches beyond its bounds at most, of all the looks: grown artwork, whose
     * ring lies inside it, and a control's growth with the ring just outside it. The room to keep between an element
     * and its neighbours or a clipping ancestor, so nothing covers or cuts it.
     */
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

/** The window's [FocusLook]: the app provides it with its sizes and colours. */
public val LocalFocusLook: ProvidableCompositionLocal<FocusLook> = compositionLocalOf { FocusLook() }

/** [FocusLook.ringColor]'s default: a ring colour an app sets in one place instead of a theme's content colour. */
public val LocalFocusRingColor: ProvidableCompositionLocal<Color> = compositionLocalOf { Color.Black }

private enum class FocusStyle { ARTWORK, CONTROL, CONTROL_RING, CONTROL_INSET }

/** How much an element of [style] grows where focused, in [this] look. */
private fun FocusLook.scaleOf(style: FocusStyle): Float = if (style == FocusStyle.ARTWORK) artworkScale else controlScale

/**
 * The most a focused element grows on each side: a wide row (a setting, a recent search) grown by the whole scale would
 * swell over the elements beside it.
 */
private val MaxFocusGrowth = 8.dp

/** The gap between a control's edge and its ring: outside it ([focusGrowth] with `ring`) or inside it ([focusInset]). */
private val RingGap = 2.dp

private data class FocusIndicationElement(
    val shape: Shape,
    val style: FocusStyle,
    val external: Boolean? = null,
    val grows: Boolean = true,
) : ModifierNodeElement<FocusIndicationNode>() {
    override fun create() = FocusIndicationNode(shape, style, grows).also { node -> external?.let { node.focusChanged(it) } }

    override fun update(node: FocusIndicationNode) {
        node.shape = shape
        node.style = style
        node.grows = grows
        external?.let { node.focusChanged(it) }
        node.retarget(snap = false)
        node.invalidateDraw()
    }
}

private class FocusIndicationNode(var shape: Shape, var style: FocusStyle, var grows: Boolean) :
    Modifier.Node(),
    FocusEventModifierNode,
    DrawModifierNode,
    ObserverModifierNode,
    CompositionLocalConsumerModifierNode {
    private var focused = false
    private var external = false

    // The look, as last read while attached; observed, so a look provided anew while focused applies at once.
    private var look = FocusLook()

    // 0 → 1 as the element takes focus: how much of its growth is drawn.
    private val grown = Animatable(0f)

    override fun onFocusEvent(focusState: FocusState) {
        if (!external) update(focusState.isFocused)
    }

    /** The focus of a target elsewhere (the tile around this artwork). */
    fun focusChanged(now: Boolean) {
        external = true
        update(now)
    }

    // An element attached focused (composed with its tile focused) starts grown.
    override fun onAttach() {
        observeLook()
        retarget(snap = true)
    }

    override fun onObservedReadsChanged() {
        observeLook()
        retarget(snap = false)
    }

    private fun observeLook() = observeReads { look = currentValueOf(LocalFocusLook) }

    private fun update(now: Boolean) {
        if (now == focused) return
        focused = now
        if (!isAttached) return
        invalidateDraw()
        retarget(snap = false)
    }

    /**
     * Grows or shrinks to what focus and the look ask now. Snaps where [snap] (the element just attached), or where the
     * look doesn't animate; a detached node (losing focus as it leaves) has nothing left to draw and starts over at
     * [onAttach].
     */
    fun retarget(snap: Boolean) {
        if (!isAttached) return
        val target = if (focused && grows && look.scaleOf(style) > 1f) 1f else 0f
        val jump = snap || !look.animate
        if (grown.targetValue == target && (!jump || grown.value == target)) return
        coroutineScope.launch {
            if (jump) grown.snapTo(target) else grown.animateTo(target, tween(durationMillis = 120))
        }
    }

    // The scale is drawn, not laid out: no layer (a layer would cull what is drawn outside the bounds), and the
    // element keeps its place and hit area.
    override fun ContentDrawScope.draw() {
        val look = currentValueOf(LocalFocusLook)
        val visible = focusShown()
        val scale = look.scaleOf(style)
        val growth = if (visible && grows && scale > 1f) min(scale - 1f, 2 * MaxFocusGrowth.toPx() / max(size.width, size.height)) else 0f
        scale(1f + growth * grown.value) {
            this@draw.drawContent()
            if (!focused || style == FocusStyle.CONTROL || !visible) return@scale
            val width = look.ring.toPx()
            // Artwork: on its own edge, inside the bounds. A control: just outside, clear of its focused fill, in the
            // colour of where it sits (white over a video); or, inset, as far inside it.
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
 * Remembers which element of a screen had focus, so it gets focus back when the user returns (Back from the next
 * screen restores the row they left from, a destination shown again the element it left). Survives the screen leaving
 * composition while its route stays on a stack (it is saveable); keys are the screen's own stable ids. Elements join it
 * with [rememberFocus]; it holds the keys of the elements on screen, and the one focused last.
 */
@Stable
public class FocusMemory internal constructor(initial: String?) {
    /** The key of the element that had focus last. */
    public var lastFocused: String? = initial
        private set

    /** The key of the element that has focus now, if one of this memory's has it. */
    public var focusedKey: String? = null
        private set

    /**
     * The key of the element that has focus because the screen put it there itself ([restore]'s fallback, [place]),
     * while it keeps it and the user leaves the screen alone: focus the user neither moved nor came back to, on a
     * screen they haven't pressed, touched or scrolled ([endPlacement]), which the screen may move on as its content
     * arrives. Null for the remembered element [restore] gives focus back to.
     */
    internal var placedKey: String? = null
        private set

    /** The key of the element that has focus where the screen placed it ([placedKey]), if it has. */
    internal val placedFocus: String? get() = focusedKey?.takeIf { it == placedKey }

    /**
     * Whether focus is on one of this memory's elements ([focusedKey]) because the screen put it there itself (its
     * [RestoreFocus] fallback), and the user hasn't moved it, pressed, touched or scrolled the screen since: focus the
     * screen may still move as its content arrives (a list keeping its top in view while rows come in above).
     */
    public val focusPlaced: Boolean get() = placedFocus != null

    /**
     * Ends the placement ([place], [focusPlaced]): focus stays where it is, but is no longer the screen's to move, as if
     * the user had moved it. The memory ends it by itself when the placed element loses focus and when the user takes
     * the screen over with the pointer (a press, a touch, the wheel); call this for input it can't see, such as typing
     * into a field. Calling it with no placement in force does nothing.
     */
    public fun endPlacement() {
        placedKey = null
    }

    // Held only for keys an element is attached under ([attach]), or the one focused last: a modifier built and never
    // attached (a composition abandoned, a modifier discarded) leaves nothing behind.
    private val requesters = HashMap<String, FocusRequester>()

    // One callback per key, so an element composed again under the same key gets an equal modifier and can skip.
    private val callbacks = HashMap<String, (FocusState) -> Unit>()

    // How many elements are attached under each key ([rememberFocus]). A key none is attached under (a card scrolled out
    // of its list, a search's old results) loses its requester and callback, unless it is [lastFocused], so the memory
    // holds what is on screen, not every key it saw in the session.
    private val attached = HashMap<String, Int>()

    /** The screen this memory is composed in ([LocalScreenFocus]), whose home it becomes when one of its elements has focus. */
    internal var screen: ScreenFocus? = null

    /** The [FocusRequester] of the element under [key]: the one it holds, else a new one it takes on [attach]. */
    internal fun requester(key: String): FocusRequester = requesters[key] ?: FocusRequester()

    /** The focus callback of the element under [key]: the one it holds, else a new one it takes on [attach]. */
    internal fun onFocusChanged(key: String): (FocusState) -> Unit = callbacks[key] ?: { onFocusChanged(key, it.isFocused) }

    /** Whether the memory holds a requester or callback under [key]. */
    internal fun holds(key: String): Boolean = key in requesters || key in callbacks

    /** An element under [key] holding [requester] and [callback] is attached. */
    internal fun attach(key: String, requester: FocusRequester, callback: (FocusState) -> Unit) {
        requesters[key] = requester
        callbacks[key] = callback
        attached[key] = (attached[key] ?: 0) + 1
    }

    /** An element under [key] is detached. */
    internal fun detach(key: String) {
        val left = (attached[key] ?: return) - 1
        if (left > 0) {
            attached[key] = left
            return
        }
        attached.remove(key)
        if (key != lastFocused) release(key)
    }

    private fun release(key: String) {
        requesters.remove(key)
        callbacks.remove(key)
    }

    private fun onFocusChanged(key: String, focused: Boolean) {
        if (focused) {
            val previous = lastFocused
            lastFocused = key
            focusedKey = key
            screen?.memory = this
            // The element focused before, kept while it was the last focused, can go now if it left the screen.
            if (previous != null && previous != key && previous !in attached) release(previous)
        } else {
            if (focusedKey == key) focusedKey = null
            if (placedKey == key) placedKey = null
        }
    }

    /** The screen's element focus falls back on ([RestoreFocus]'s fallback: a grid's first card). */
    internal var fallback: String? = null

    /** Whether focus may go back to the remembered element under a key ([RestoreFocus]'s `remembered`). */
    internal var remembered: (String) -> Boolean = { true }

    /** Moves focus to the element under [key]; false when none is attached under it, or it can't take focus. */
    public fun focus(key: String): Boolean = requesters[key]?.requestFocus() == true

    /**
     * Moves focus to the element under [key] as the screen's own choice: a placement, which [focusPlaced] reports and
     * the screen may move on as its content arrives, until it ends ([endPlacement]). True if the element has focus as a
     * placement after the call. Calling it again for the element already placed changes nothing, so it may be called
     * every frame; it does move focus back if the user moved it away, so the app stops calling it once the user acts.
     * For a key no element is attached under (or whose element can't take focus) it returns false and changes
     * nothing: neither focus nor a placement in force.
     */
    public fun place(key: String): Boolean {
        if (!focus(key)) return false
        placedKey = key
        return true
    }

    /**
     * Moves focus to the remembered element, or to [fallback] when there is none, it is gone or it may not take focus
     * back now ([RestoreFocus]'s `remembered`; focus the screen placed: [focusPlaced]); true if it moved.
     */
    public fun restore(fallback: String? = null): Boolean {
        lastFocused?.takeIf(remembered)?.let { key -> if (requesters[key]?.requestFocus() == true) return true }
        if (fallback == null || requesters[fallback]?.requestFocus() != true) return false
        placedKey = fallback
        return true
    }

    internal companion object {
        val saver = Saver<FocusMemory, String>(save = { it.lastFocused ?: "" }, restore = { FocusMemory(it.ifEmpty { null }) })
    }
}

/**
 * A screen's [FocusMemory]. While it is composed an overlay opened from one of its elements gives focus back to exactly
 * that element when it closes, or to the control nearest its place once the element is gone (a menu's action removed it:
 * a card taken out of its row; [FocusHost.closed]), and focus that drops on its screen goes back through it
 * ([ScreenFocus]): from the moment it is composed on a screen whose memory is not yet known, so focus that drops as the
 * screen comes back (the screen it opened leaving with the focused element) goes to the element it remembers, not to the
 * screen's first element.
 */
@Composable
public fun rememberFocusMemory(): FocusMemory {
    val memory = rememberSaveable(saver = FocusMemory.saver) { FocusMemory(null) }
    val host = LocalFocusHost.current
    val screen = LocalScreenFocus.current
    DisposableEffect(host, screen, memory) {
        host?.memories?.add(memory)
        memory.screen = screen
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
 * Makes this element's focus part of [memory] under [key]. Place it before the element's focus target. The memory keeps
 * the key while the element is attached, and after that only while it is the one focused last.
 *
 * [requester], where given, is the element's own: for an element the screen also points at elsewhere (a group's
 * [focusEntry], a focus restorer's fallback, a neighbour's `focusProperties`). Else the memory gives the element one.
 */
public fun Modifier.rememberFocus(memory: FocusMemory, key: String, requester: FocusRequester? = null): Modifier {
    val own = requester ?: memory.requester(key)
    val callback = memory.onFocusChanged(key)
    return focusRequester(own).onFocusChanged(callback) then FocusKeyElement(memory, key, own, callback)
}

/** Tells [memory] while an element under [key] is attached ([FocusMemory.attach], [FocusMemory.detach]). */
private data class FocusKeyElement(
    val memory: FocusMemory,
    val key: String,
    val requester: FocusRequester,
    val callback: (FocusState) -> Unit,
) : ModifierNodeElement<FocusKeyNode>() {
    override fun create() = FocusKeyNode(memory, key, requester, callback)

    override fun update(node: FocusKeyNode) = node.update(memory, key, requester, callback)
}

private class FocusKeyNode(
    private var memory: FocusMemory,
    private var key: String,
    private var requester: FocusRequester,
    private var callback: (FocusState) -> Unit,
) : Modifier.Node() {
    override fun onAttach() = memory.attach(key, requester, callback)

    override fun onDetach() = memory.detach(key)

    fun update(memory: FocusMemory, key: String, requester: FocusRequester, callback: (FocusState) -> Unit) {
        if (isAttached) this.memory.detach(this.key)
        this.memory = memory
        this.key = key
        this.requester = requester
        this.callback = callback
        if (isAttached) memory.attach(key, requester, callback)
    }
}

/**
 * Once [ready] (the screen's focusable content is on its way) and the screen is on view ([ScreenFocus.onView]: the top
 * one with no sheet over it), gives focus back to the element [memory] remembers, or to [fallback] the first time. Runs
 * again when either turns true after being false, so a screen that comes on view with nothing of it focused gets focus
 * too: a list opened in a sheet over a detail page closing hands focus to the page's main action, not to the
 * navigation. In touch mode (Android, after a tap; desktop, after a click) only the first time: coming back leaves focus
 * alone, as Android focuses nothing while the user touches the screen (clickable elements can't take it then, and the
 * fallback would, raising the keyboard over a search's results). A screen whose [fallback] can sit off screen gives
 * none in touch mode until it is on screen whole (a grid's first card): focus taken after a click or a tap never
 * scrolls the page. An overlay closing over an element that is gone gives focus to [fallback] too, once no control of
 * the screen is on view. On the desktop, where an arrow key reaches nothing while nothing has focus (Compose moves
 * focus with Tab only), a screen coming back after a click with nothing in the app focused holds focus itself, unseen
 * ([ScreenFocus]): the first arrow key takes it to the remembered element, as Android's first key out of touch mode
 * does.
 *
 * Once the input leaves touch mode (Android's first key after a touch, which puts focus on the window's first element,
 * the navigation; a desktop key after a click) with nothing of the screen focused, focus comes to the screen as it
 * would have as it came on view, not to the navigation: unless focus was outside the screen as the touch began (the
 * user had walked to the navigation), or that key itself took focus out of the screen. A change of the input mode ends
 * any request still waiting, and none outlasts the screen leaving view, an overlay opening over it or closing, or the
 * user's key or press taking focus to one of its elements (a field the user went to while the content was on its way);
 * focus the platform gave one of its elements (the window's first) is the screen's to replace. On the desktop nothing
 * moves focus as the app's own input ends touch mode (through its [FocusVisibility], [LocalFocusVisibility]: a key that
 * reached the element that has focus, which [trackFocusVisibility] sees out of touch mode, or input reported to
 * [FocusVisibility.reportNonPointerInput], a game controller's): focus on an element after that input (where the click
 * left it, or where the input took it: a sheet's chips or its header's buttons as much as the navigation) stays, in
 * the content as in a [FocusLayer]. Touch mode Compose ends itself (its Tab with no element focused, which then
 * focuses the window's first) brings the screen's focus, as does input that left no element focused.
 *
 * Under a [FocusHostBox] its two guarded requests (as the screen comes on view with its content ready, and as touch
 * mode ends, each asked once per frame until it takes) move focus only from the top [FocusLayer], the newest that owns
 * focus (a sheet's own list); outside one (the content, an overlay drawn without one) only while no overlay is open.
 * One that may not doesn't start, and one that is waiting ends once it may not, or an overlay closes (one that had
 * focus offers it back itself), or, in a layer, once another layer has come to own focus, even if it gave focus back
 * before the next frame. The fallback's follow (below) moves focus only from one of this memory's elements, and a
 * screen coming on view holds focus only from another screen, or, on the desktop after a click, while nothing in the app
 * has it: neither takes focus from an overlay over this one.
 *
 * A screen that comes on view while another screen has focus (pushed over it, or popped back to) takes focus at once,
 * holding it itself until its content is [ready].
 *
 * Focus a key took out of the screen since it came on view (the user walked to the navigation while the screen's
 * content was on its way) stays where the user put it while it is outside the screen: on a slow TV box a screen's
 * content can arrive seconds after Back, while the remote already walks the navigation.
 *
 * A screen's content arrives in any order (rows from several sources, a page's secondary actions after its title), so
 * [fallback] can change after focus came to it. Focus the screen placed itself ([FocusMemory.focusPlaced]: before the
 * user moved it, pressed, touched or scrolled the screen) follows to the new [fallback], as if the content had come in
 * order; left where it was, it would sit below what came above it (the first press would walk through it), or on a
 * secondary action while the main one came.
 *
 * Lazily composed items (a list's rows, a shelf's cards inside a row) can take several frames to attach, more so while
 * the window isn't in front, so it asks once per frame until an element takes focus, for about two seconds. Without
 * that, a screen could open with nothing focused, and the arrow keys and the D-pad would do nothing.
 *
 * [remembered] says whether focus may go back to the remembered element under a key now; one it may not gives way to
 * [fallback] (a row of a server since removed; a search field while results show, where focus would raise the keyboard
 * over them).
 */
@Composable
public fun RestoreFocus(memory: FocusMemory, ready: Boolean, fallback: String?, remembered: (String) -> Boolean = { true }) {
    val currentFallback by rememberUpdatedState(fallback)
    SideEffect {
        memory.fallback = fallback
        memory.remembered = remembered
    }
    val inputMode = LocalInputModeManager.current
    val screen = LocalScreenFocus.current
    val onView by remember(screen) { derivedStateOf { screen?.onView?.invoke() != false } }
    // The keys that had taken focus out of the screen when it came on view.
    val exitsOnView = remember(screen, onView) { screen?.keyExits }
    val viewHost = LocalFocusHost.current
    val currentLayer by rememberUpdatedState(LocalFocusLayer.current)
    val visibility by rememberUpdatedState(LocalFocusVisibility.current)
    HoldsFocusOnView(screen, onView)
    LaunchedEffect(ready && onView) {
        if (!ready || !onView) return@LaunchedEffect
        // Focus to the remembered element, else the fallback, once per frame until one takes it, for as long as the
        // input stays as it is ([touch]); in Android's touch mode, where the screen's elements can't take focus, asked
        // once. Not asked from a layer that isn't on top ([FocusHost.onTop]); given up once the screen is off view, its
        // layer isn't on top or another took focus, or an overlay closes (it offers focus back), a key takes focus out
        // of the screen since [exits] keys had, or one of the screen's elements has focus that isn't the platform's:
        // after the user's input (a field the user went to while the content was on its way), or at all while the
        // screen is getting its focus back after a touch ([afterTouch]), which any input of the user's after that
        // touch's last key ends too, wherever focus is.
        suspend fun restore(exits: Int?, touch: Boolean, afterTouch: Boolean) {
            // In a layer, the layer and its host as the request starts; outside one, the host as the content came ready
            // on view, as before layers.
            val layer = currentLayer
            val host = layer?.host ?: viewHost
            // The user's input: in a layer, as the box counts it ([AppFocus.live]); outside one, on the host.
            val app = if (layer != null) host?.appFocus?.live else host?.appFocus
            val inputs = app?.inputs
            val closings = host?.closings
            val ownerships = host?.ownerships
            if (host != null && layer != null && !host.onTop(layer)) return
            fun mayRestore(): Boolean {
                if (screen?.onView?.invoke() == false || (inputMode.inputMode == InputMode.Touch) != touch) return false
                if (host != null && (!host.onTop(layer) || host.closings != closings)) return false
                // In a layer: no other layer took focus meanwhile, even one that gave it back since.
                if (host != null && layer != null && host.ownerships != ownerships) return false
                if (afterTouch && app?.inputs != inputs) return false
                if (screen?.onElement ?: (memory.focusedKey != null)) return !afterTouch && app?.inputs == inputs
                return screen == null || screen.focused || screen.keyExits == exits
            }
            repeat(if (touch && !desktopApp) 1 else FOCUS_RETRY_FRAMES) {
                withFrameNanos { }
                if (!mayRestore()) return
                if (!memory.restore(currentFallback)) return@repeat
                // Asked from outside the app's content (a closing sheet still holds focus while it slides away), focus
                // can go where the content's focus restorer saw it last (the navigation) instead; asked again from
                // there, it moves to the element.
                if (memory.focusedKey == null) {
                    withFrameNanos { }
                    if (mayRestore()) memory.restore(currentFallback)
                }
                return
            }
        }

        // On the desktop, a screen coming back after a click holds focus itself for the first arrow key.
        suspend fun holdAfterClick() {
            if (!desktopApp || screen == null) return
            // The screen it came back from may hold focus for a frame or more as it leaves.
            repeat(FOCUS_RETRY_FRAMES) {
                withFrameNanos { }
                if (screen.focused || inputMode.inputMode != InputMode.Touch) return
                if (viewHost?.appFocus?.held != true) {
                    screen.hold()
                    return
                }
            }
        }

        // On the desktop, where the app's own input has come out of touch mode since it began
        // ([FocusVisibility.keyboardInputs] of [touchSource], read with the input mode as it went into touch mode, or as
        // the app's FocusVisibility was replaced while in it: [touchInputs]), nothing moved focus as the touch ended, so
        // focus on an element now (where the click left it, or that input took it) is the user's. Compose's own Tab with
        // no element focused counts no such input, and focus on the [FocusHost.holder] is on no element. A count of
        // another FocusVisibility than the one read says nothing.
        var touchSource: FocusVisibility? = null
        var touchInputs = 0
        fun inputKeptFocus(): Boolean {
            val source = visibility
            if (!desktopApp || source !== touchSource || source.keyboardInputs == touchInputs) return false
            val layer = currentLayer
            val host = layer?.host ?: viewHost ?: return false
            val app = if (layer != null) host.appFocus.live else host.appFocus
            return app.held && !host.holder.held
        }

        // Where focus was as the input last went into touch mode: the keys that had taken it out of the screen, and
        // whether it was outside the screen (the navigation).
        var exits = exitsOnView
        var elsewhere = false
        var was: Boolean? = null
        // The input mode with the app's FocusVisibility and its count, read together. Going into touch mode, or the
        // FocusVisibility replaced while in it, reads the count from then; only a change of the input mode reaches the
        // collector below, so a replacement doesn't end what the mode started.
        var inTouch = false
        val modes = snapshotFlow { Triple(inputMode.inputMode == InputMode.Touch, visibility, visibility.keyboardInputs) }
        val touches = modes.onEach { (touch, source, keyboardInputs) ->
            if (touch && (!inTouch || source !== touchSource)) {
                touchSource = source
                touchInputs = keyboardInputs
            }
            inTouch = touch
        }
        // Each change of the input mode ends what the last one started.
        touches.map { it.first }.distinctUntilChanged().collectLatest { touch ->
            val first = was == null
            val left = was == true && !touch
            was = touch
            when {
                first -> if (touch && memory.lastFocused != null) holdAfterClick() else restore(exitsOnView, touch, false)
                touch -> {
                    exits = screen?.keyExits
                    elsewhere = viewHost?.appFocus?.held == true && !(screen?.focused ?: (memory.focusedKey != null))
                }
                // The key that ends a touch (on Android it puts focus on the window's first element, the navigation)
                // brings the screen's focus, as it would have come on view, where nothing of the screen has it: unless
                // focus was outside the screen before the touch, or that key took it out, or, on the desktop, the app's
                // own input that ended it left focus on an element.
                left -> if (!elsewhere && !(screen?.focused ?: (memory.focusedKey != null)) && !inputKeptFocus()) restore(exits, false, true)
            }
        }
    }
    LaunchedEffect(fallback) {
        val placed = memory.placedFocus
        if (fallback == null || placed == null || placed == fallback) return@LaunchedEffect
        // The new fallback may compose with the next measure (a list's new first row).
        repeat(FOCUS_RETRY_FRAMES) {
            withFrameNanos { }
            if (memory.placedFocus != placed || memory.place(fallback)) return@LaunchedEffect
        }
    }
}

/**
 * A screen that comes on view ([onView]) while another screen has focus (pushed over it, or popped back to) takes focus
 * at once, holding it itself ([ScreenFocus.hold]) while its content is on its way: else the covered screen's element
 * leaving drops focus, and Android hands it to the window's first element, the navigation (on TV opening its column),
 * where it stays until the content comes. Not in touch mode.
 */
@Composable
private fun HoldsFocusOnView(screen: ScreenFocus?, onView: Boolean) {
    val inputMode = LocalInputModeManager.current
    val host = LocalFocusHost.current
    LaunchedEffect(onView) {
        if (!onView || screen == null || inputMode.inputMode == InputMode.Touch) return@LaunchedEffect
        if (host?.screens?.any { it !== screen && it.focused } == true) screen.hold()
    }
}

/**
 * Once per [key] while [ready], moves focus into the group [requester] is on (to its first element that can take
 * focus): for a pane that replaces the element that had focus (a settings section pushed over the list), where a remote
 * would otherwise find focus back in the navigation. A screen pushed over the one that has focus holds it meanwhile, its
 * content still loading ([ready] false: nothing for [requester] yet). Asks once per frame until an element takes it,
 * for about two seconds. Not in touch mode, where Android focuses nothing.
 */
@Composable
public fun FocusInto(requester: FocusRequester, key: Any?, ready: Boolean = true) {
    val inputMode = LocalInputModeManager.current
    val screen = LocalScreenFocus.current
    val onView by remember(screen) { derivedStateOf { screen?.onView?.invoke() != false } }
    HoldsFocusOnView(screen, onView)
    LaunchedEffect(key, ready) {
        if (!ready || inputMode.inputMode == InputMode.Touch) return@LaunchedEffect
        repeat(FOCUS_RETRY_FRAMES) {
            withFrameNanos { }
            if (requester.requestFocus()) return@LaunchedEffect
        }
    }
}

/**
 * A screen of the back stack as a focus group that focus enters only while [open]: for the screen the user sees, the
 * top one with no sheet over it. A screen under a sheet, under the screen pushed over it or leaving takes no focus,
 * asked for ([RestoreFocus], a card's own request) or moved to with the arrow keys, so a key pressed meanwhile never
 * lands on it; focus already in it stays until the screen on view takes it.
 */
public fun Modifier.focusGate(open: () -> Boolean): Modifier =
    focusProperties { onEnter = { if (!open()) cancelFocusChange() } }.focusGroup()

/** The focus moves of the arrow keys and a D-pad. */
internal val DirectionalMoves = setOf(FocusDirection.Left, FocusDirection.Right, FocusDirection.Up, FocusDirection.Down)

/**
 * Makes this element a focus group that an arrow key's or a D-pad's move enters on the element that had focus in it
 * last, else on [entry]'s (its first, primary or selected element), so where the move lands doesn't depend on how the
 * group lays its elements out: Compose's own pick, the element nearest the move, follows text wrap, label widths and
 * how many elements there are. Where neither can take focus (gone, disabled, [entry] null) Compose picks. Focus asked
 * for an element in the group, and Tab, go where they would. The group competes as one rectangle in a move's search.
 */
@Composable
public fun Modifier.focusEntry(entry: FocusRequester?): Modifier = focusEntry { entry?.requestFocus() == true }

/** [focusEntry] whose entry is [memory]'s element under [key] ([rememberFocus]); null: none. */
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

/**
 * How many frames focus is asked for while what should take it may not be composed yet ([RestoreFocus], [FocusInto],
 * [focusHome]): about two seconds.
 */
internal const val FOCUS_RETRY_FRAMES = 120
