package dev.edde746.focus

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.focus.Focusability
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A surface the D-pad works in (a player, a screen) never sits on view with nothing focused. When its focused element
 * is disabled or leaves, Compose drops focus, and the platform leaves it nowhere (desktop) or on the window's first
 * element (Android). [home] then moves focus to where the surface keeps it (a player's play/pause) and says whether it
 * could; it is asked again for about two seconds, then at each D-pad key. Of nested surfaces the innermost takes the
 * drop. Not in touch mode.
 *
 * Place it before the `focusable` the surface is, inside a [FocusHostBox]. For a group of elements: [focusHomeGroup].
 */
public fun Modifier.focusHome(home: () -> Boolean): Modifier = this then FocusHomeElement(home, group = false)

/**
 * [focusHome] for a surface that is a group of elements, before its focus group. It takes focus itself while [home]
 * can't, so the D-pad's keys still reach it.
 */
public fun Modifier.focusHomeGroup(home: () -> Boolean): Modifier = this then FocusHomeElement(home, group = true)

private val DpadKeys = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.DirectionCenter)

internal data class FocusHomeElement(
    val home: () -> Boolean,
    val group: Boolean,
    val screen: ScreenFocus? = null,
    val layer: FocusLayerState? = null,
) : ModifierNodeElement<FocusHomeNode>() {
    override fun create() = FocusHomeNode(home, group, screen, layer)

    override fun update(node: FocusHomeNode) {
        node.home = home
        node.bind(screen, layer)
    }
}

internal class FocusHomeNode(var home: () -> Boolean, group: Boolean, private var screen: ScreenFocus?, private var layer: FocusLayerState?) :
    DelegatingNode(),
    FocusEventModifierNode,
    KeyInputModifierNode,
    CompositionLocalConsumerModifierNode {
    /** Focusable only while a group surface holds focus itself. */
    private val group = if (group) delegate(FocusTargetModifierNode(focusability = Focusability.Never)) else null
    private var focus: FocusState? = null

    /** The surface itself has focus, not one of its elements. */
    val holding: Boolean get() = focus?.isFocused == true

    val onElement: Boolean get() = focus?.let { it.hasFocus && !it.isFocused } == true

    private val touch: Boolean get() = currentValueOf(LocalInputModeManager).inputMode == InputMode.Touch
    private val app: AppFocus? get() = currentValueOf(LocalFocusHost)?.appFocus

    override fun onAttach() {
        screen?.homeNode = this
        layer?.let {
            it.node = this
            it.inContent = findNearestAncestor(ContentKey) != null
        }
    }

    override fun onDetach() {
        unbind()
        app?.rest(this, false)
    }

    fun bind(screen: ScreenFocus?, layer: FocusLayerState?) {
        if (this.screen === screen && this.layer === layer) return
        unbind()
        this.screen = screen
        this.layer = layer
        if (isAttached) onAttach()
    }

    private fun unbind() {
        if (screen?.homeNode === this) screen?.homeNode = null
        if (layer?.node === this) layer?.node = null
    }

    override fun onFocusEvent(focusState: FocusState) {
        val had = focus?.hasFocus == true
        focus = focusState
        if (!isAttached) return
        val app = app
        if (group != null) app?.rest(this, focusState.isFocused)
        // The group takes no focus again once it has gone on; not changed in the middle of Compose's own focus change.
        if (!focusState.isFocused && group?.focusability == Focusability.Always) {
            coroutineScope.launch { if (!holding) group.focusability = Focusability.Never }
        }
        // Compose moves focus before telling the one losing it: nothing focused now is a drop.
        val dropped = had && !focusState.hasFocus && app?.held == false
        // An open modal layer holds focus in touch mode too, so the first key reaches it.
        val recovers = dropped && (!touch || layer?.holds == true)
        layer?.focusChanged(focusState.hasFocus, recovers)
        if (recovers) app.dropped(this)
    }

    /** Focus dropped from the surface: back to where it belongs. False where the surface can't take it. */
    suspend fun recover(): Boolean = when {
        // Where the platform put focus meanwhile (Android: the window's first element) was no one's choice.
        onElement || currentValueOf(LocalFocusHost)?.follow() == true -> true
        touch -> hold()
        else -> enter()
    }

    /** Focus to the surface's home, asked again for a while; the surface holds focus itself meanwhile. */
    suspend fun enter(): Boolean {
        if (home()) return true
        if (!hold()) return false
        if (touch) return true
        repeat(FOCUS_RETRY_FRAMES - 1) {
            withFrameNanos { }
            if (!isAttached) return false
            if (!holding || home()) return true
        }
        return true
    }

    /** The surface takes focus itself; true if it has it. */
    fun hold(): Boolean {
        if (holding) return true
        val group = group ?: return false
        if (layer?.holds == false) return false
        group.focusability = Focusability.Always
        if (group.requestFocus()) return true
        group.focusability = Focusability.Never
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown || !holding || event.key !in DpadKeys) return false
        home()
        // Else the key moves focus on, but never out of a layer that keeps focus.
        return !holding || layer?.holds == true
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean = false
}

/** The focus of everything in a [FocusHostBox]: whether anything has it, and who takes it when it drops. */
internal class AppFocus {
    private var node: AppFocusNode? = null

    // The surface, or the [FocusHolder], that holds focus itself.
    private var resting: Any? = null

    val attached: Boolean get() = node != null
    val touch: Boolean get() = node?.touch == true

    /** Touch mode, and not the desktop's, which a mouse click begins. */
    val touchScreen: Boolean get() = touch && node?.desktop == false
    val held: Boolean get() = node?.group?.focusState?.hasFocus == true

    val onElement: Boolean get() = held && resting == null

    // Null while focus hasn't come or gone since touch mode ended.
    private var atTouchEnd: Boolean? = null

    /**
     * Focus was on an element as touch mode ended last: it didn't come from nowhere with the key that ended it, as
     * Compose's own Tab brings it to the window's first element.
     */
    val keptThroughTouch: Boolean get() = atTouchEnd ?: onElement

    /** How many keys have gone down and pointers pressed: the user's input. */
    var inputs = 0
        private set

    val handOffs = HashSet<Any>()

    // The surfaces focus dropped from, innermost first, until [recovery] has begun with them.
    private val drops = ArrayList<FocusHomeNode>()
    private var recovery: Job? = null

    /** Focus dropped from [surface], told by the innermost first. */
    fun dropped(surface: FocusHomeNode) {
        if (surface in drops) drops.clear()
        drops += surface
        if (drops.size > 1) return
        recovery?.cancel()
        // The app's scope, not the surface's: it may be leaving with the element that had focus.
        recovery = node?.coroutineScope?.launch {
            var frames = 0
            do withFrameNanos { } while (handOffs.isNotEmpty() && ++frames < FOCUS_RETRY_FRAMES)
            val surfaces = drops.toList()
            drops.clear()
            for (told in surfaces) if (told.isAttached && told.recover()) break
        }
    }

    /** [holder] holds focus itself ([rests]), or no longer does. */
    fun rest(holder: Any, rests: Boolean) {
        if (rests == (resting === holder)) return
        noteTouchEnd(onElement)
        resting = if (rests) holder else null
    }

    private fun noteTouchEnd(onElement: Boolean) {
        if (atTouchEnd == null && node?.touch == false) atTouchEnd = onElement
    }

    val modifier: Modifier = AppFocusElement(this)

    private data class AppFocusElement(val focus: AppFocus) : ModifierNodeElement<AppFocusNode>() {
        override fun create() = AppFocusNode(focus)

        override fun update(node: AppFocusNode) = Unit
    }

    private class AppFocusNode(private val focus: AppFocus) :
        DelegatingNode(),
        KeyInputModifierNode,
        PointerInputModifierNode,
        ObserverModifierNode,
        CompositionLocalConsumerModifierNode {
        val group = delegate(
            FocusTargetModifierNode(focusability = Focusability.Never) { previous, current ->
                if (previous.hasFocus != current.hasFocus) focus.noteTouchEnd(previous.hasFocus && focus.resting == null)
            },
        )
        val touch: Boolean get() = currentValueOf(LocalInputModeManager).inputMode == InputMode.Touch
        val desktop: Boolean get() = currentValueOf(LocalDesktopApp)

        override fun onAttach() {
            focus.node = this
            onObservedReadsChanged()
        }

        override fun onDetach() {
            if (focus.node === this) focus.node = null
            focus.drops.clear()
        }

        override fun onObservedReadsChanged() = observeReads { if (touch) focus.atTouchEnd = null }

        override fun onPreKeyEvent(event: KeyEvent): Boolean {
            if (event.type == KeyEventType.KeyDown) focus.inputs++
            return false
        }

        override fun onKeyEvent(event: KeyEvent): Boolean = false

        override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
            if (pass == PointerEventPass.Initial && pointerEvent.type == PointerEventType.Press) focus.inputs++
        }

        override fun onCancelPointerInput() = Unit
    }
}

/**
 * A screen of the back stack as a [focusHomeGroup] surface: focus that drops in it goes back to the element its
 * [FocusMemory] remembers, else to [RestoreFocus]'s fallback, else to its first element. [onView]: whether the screen
 * is the one the user sees, read in a snapshot. Put [modifier] before the screen's focus group ([focusGate]), and
 * provide the screen to its content ([LocalScreenFocus]).
 */
@Stable
public class ScreenFocus(public val onView: () -> Boolean) {
    internal var memory: FocusMemory? = null

    /** Focus is in the screen, which may hold it itself. */
    internal var focused = false

    /** How many times a key took focus out of the screen: the user's moves to the navigation. */
    internal var keyExits = 0

    private val group = FocusRequester()

    internal var anchor: ScreenAnchorNode? = null

    internal var homeNode: FocusHomeNode? = null

    internal fun home(): Boolean = memory?.let { it.restore(it.fallback) } == true || group.requestFocus()

    /** The screen takes focus itself, on none of its elements, for the next D-pad key. */
    internal fun hold(): Boolean = homeNode?.hold() == true

    internal val onElement: Boolean get() = homeNode?.onElement == true

    public val modifier: Modifier = Modifier
        .then(ScreenAnchorElement(this))
        .then(FocusHomeElement(::home, group = true, screen = this))
        .focusRequester(group)
        .pointerInput(this) {
            awaitPointerEventScope {
                while (true) {
                    val type = awaitPointerEvent(PointerEventPass.Initial).type
                    if (type == PointerEventType.Press || type == PointerEventType.Scroll) memory?.endPlacement()
                }
            }
        }
}

private data class ScreenAnchorElement(val screen: ScreenFocus) : ModifierNodeElement<ScreenAnchorNode>() {
    override fun create() = ScreenAnchorNode(screen)

    override fun update(node: ScreenAnchorNode) = node.bind(screen)
}

/** A [ScreenFocus]'s node: registers the screen with its [FocusHost], and hears its focus and keys. */
internal class ScreenAnchorNode(screen: ScreenFocus) :
    Modifier.Node(),
    TraversableNode,
    CompositionLocalConsumerModifierNode,
    FocusEventModifierNode,
    KeyInputModifierNode {
    override val traverseKey: Any get() = ScreenAnchorKey

    var screen: ScreenFocus = screen
        private set
    private var host: FocusHost? = null

    // Between a key's down and its up: Compose moves focus for an arrow after the screen has seen the key.
    private var keyDown = false

    override fun onAttach() {
        screen.anchor = this
        host = currentValueOf(LocalFocusHost)?.also { it.screens += screen }
    }

    override fun onDetach() {
        host?.screens?.remove(screen)
        host = null
        if (screen.anchor === this) screen.anchor = null
        screen.focused = false
    }

    fun bind(screen: ScreenFocus) {
        if (screen === this.screen) return
        val focused = this.screen.focused
        if (isAttached) onDetach()
        this.screen = screen
        if (!isAttached) return
        onAttach()
        screen.focused = focused
    }

    override fun onFocusEvent(focusState: FocusState) {
        val had = screen.focused
        screen.focused = focusState.hasFocus
        if (had && !focusState.hasFocus && keyDown) screen.keyExits++
        if (!focusState.hasFocus) keyDown = false
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        keyDown = event.type == KeyEventType.KeyDown
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false
}

internal object ScreenAnchorKey

/** The [ScreenFocus] of the screen composed here. */
public val LocalScreenFocus: ProvidableCompositionLocal<ScreenFocus?> = staticCompositionLocalOf { null }
