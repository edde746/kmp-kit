package dev.edde746.focus

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Whether focus is drawn, as browsers' "focus-visible": from a key that moves through the app by focus until the next
 * press of the mouse or a touch. Start it hidden on phones, tablets and the desktop, and visible on TV.
 */
@Stable
public class FocusVisibility(initial: Boolean) {
    public var visible: Boolean by mutableStateOf(initial)
        internal set

    internal var arrowOwner: OwnsArrowsNode? = null

    /** Compose's input mode, on the desktop, while [trackFocusVisibility] is attached. */
    internal var inputMode: InputModeManager? = null

    /**
     * Input that moves focus without a key event of the window's own (a game controller the app reads itself): focus
     * shows.
     */
    public fun reportNonPointerInput() {
        visible = true
        inputMode?.requestInputMode(InputMode.Keyboard)
    }
}

/** The app's [FocusVisibility] ([trackFocusVisibility] keeps it); visible where none is provided. */
public val LocalFocusVisibility: ProvidableCompositionLocal<FocusVisibility> = compositionLocalOf { FocusVisibility(true) }

/** Whether a focused element shows its focus now: [LocalFocusVisibility], and never in touch mode. */
@Composable
public fun isFocusVisible(): Boolean = LocalInputModeManager.current.inputMode != InputMode.Touch && LocalFocusVisibility.current.visible

internal fun CompositionLocalConsumerModifierNode.focusShown(): Boolean =
    currentValueOf(LocalInputModeManager).inputMode != InputMode.Touch && currentValueOf(LocalFocusVisibility).visible

/**
 * Whether this key press asks to move through the app by focus. A keyboard's Enter and Escape only act on what has
 * focus; on [tv] a remote may send Enter as a keyboard.
 */
internal fun KeyEvent.requestsFocusNavigation(tv: Boolean, ownsArrow: (Key) -> Boolean): Boolean {
    if (type != KeyEventType.KeyDown) return false
    return when (key) {
        Key.Tab, Key.DirectionCenter, Key.ButtonA, Key.Back, Key.ButtonB, Key.NavigateOut -> true
        Key.Enter, Key.NumPadEnter -> tv || !fromKeyboard()
        Key.Escape -> !fromKeyboard()
        Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight,
        Key.NumPadDirectionUp, Key.NumPadDirectionDown, Key.NumPadDirectionLeft, Key.NumPadDirectionRight,
        -> !ownsArrow(key)
        else -> isContextMenuKey()
    }
}

/**
 * Whether this key comes from a full keyboard: not a remote, a D-pad, a game controller or the system's injected keys.
 */
internal expect fun KeyEvent.fromKeyboard(): Boolean

/**
 * The text this key event types, from a device with a keyboard's letters; null for any other event, and for a remote's,
 * its digits included.
 */
internal expect fun KeyEvent.typedText(): String?

/** Whether this is a press of Backspace on a device with a keyboard's letters. */
internal expect fun KeyEvent.isTypedBackspace(): Boolean

/** Whether this is the key that opens a context menu ([Key.Menu]; on Android TV a controller's X or Y too). */
internal expect fun KeyEvent.isContextMenuKey(): Boolean

/**
 * The arrows this element [owns] while it has focus (a seek bar's Left and Right) don't show focus
 * ([trackFocusVisibility]).
 */
@Composable
public fun Modifier.ownsArrows(owns: (Key) -> Boolean): Modifier = this then OwnsArrowsElement(LocalFocusVisibility.current, owns)

private data class OwnsArrowsElement(val visibility: FocusVisibility, val owns: (Key) -> Boolean) : ModifierNodeElement<OwnsArrowsNode>() {
    override fun create() = OwnsArrowsNode(visibility, owns)

    override fun update(node: OwnsArrowsNode) = node.update(visibility, owns)
}

internal class OwnsArrowsNode(private var visibility: FocusVisibility, var owns: (Key) -> Boolean) :
    Modifier.Node(),
    FocusEventModifierNode {
    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.isFocused) visibility.arrowOwner = this else letGo()
    }

    override fun onDetach() {
        letGo()
    }

    fun update(visibility: FocusVisibility, owns: (Key) -> Boolean) {
        this.owns = owns
        if (visibility === this.visibility) return
        val owned = letGo()
        this.visibility = visibility
        if (owned) visibility.arrowOwner = this
    }

    private fun letGo(): Boolean {
        if (visibility.arrowOwner !== this) return false
        visibility.arrowOwner = null
        return true
    }
}

/**
 * [indication] (an app's [androidx.compose.foundation.LocalIndication]) with its focus layer shown only while focus
 * shows ([isFocusVisible]).
 */
public class FocusVisibleIndication(private val indication: IndicationNodeFactory) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusVisibleIndicationNode(interactionSource, indication)

    override fun equals(other: Any?): Boolean = other is FocusVisibleIndication && indication == other.indication

    override fun hashCode(): Int = indication.hashCode()
}

private class FocusVisibleIndicationNode(source: InteractionSource, indication: IndicationNodeFactory) :
    DelegatingNode(),
    CompositionLocalConsumerModifierNode {
    init {
        delegate(indication.create(FocusVisibleInteractions(source) { isAttached && focusShown() }))
    }
}

/** [source]'s interactions with its focus passed on only while [shown]. */
private class FocusVisibleInteractions(private val source: InteractionSource, private val shown: () -> Boolean) : InteractionSource {
    override val interactions: Flow<Interaction> = channelFlow {
        // The source's focus, and the one passed on.
        var focus: FocusInteraction.Focus? = null
        var passed: FocusInteraction.Focus? = null
        suspend fun pass(show: Boolean) {
            val now = focus.takeIf { show }
            if (now === passed) return
            passed?.let { send(FocusInteraction.Unfocus(it)) }
            now?.let { send(it) }
            passed = now
        }
        launch { snapshotFlow(shown).collect { pass(it) } }
        source.interactions.collect { interaction ->
            when (interaction) {
                is FocusInteraction.Focus -> {
                    focus = interaction
                    pass(shown())
                }
                is FocusInteraction.Unfocus -> {
                    if (interaction.focus === focus) focus = null
                    pass(shown())
                }
                else -> send(interaction)
            }
        }
    }
}

/**
 * Keeps [visibility] with the input: a key that moves through the app by focus (Tab, an arrow the focused element
 * doesn't own, Select, Back, a remote's Enter) shows focus, a mouse or touch press hides it. Place it once around the
 * app's content; it only watches.
 *
 * [tv]: the app is in its 10-foot layout. A keyboard's Enter then shows focus too, and on Android TV pointer input,
 * which the system synthesizes from the remote, never hides it.
 *
 * [hiddenCursor]: the window host's cursor that draws nothing (compose-dcomp's `Win32PointerIcons.None`). Given, on the
 * desktop the mouse cursor turns to it while focus shows, and moving the mouse hides focus again.
 */
@Composable
public fun Modifier.trackFocusVisibility(visibility: FocusVisibility, tv: Boolean, hiddenCursor: PointerIcon? = null): Modifier {
    // Its icon changes in place: an element removed while a press is down cancels that press, and its click.
    val cursor = if (hiddenCursor != null && LocalDesktopApp.current) {
        val visible = visibility.visible
        Modifier.pointerHoverIcon(if (visible) hiddenCursor else PointerIcon.Default, overrideDescendants = visible)
    } else {
        Modifier
    }
    return this then FocusVisibilityElement(visibility, tv, hiddenCursor != null) then cursor
}

/**
 * Whether this is a desktop JVM app, where Compose enters touch mode on a mouse press and leaves it only for its own
 * Tab, and arrow keys reach nothing while nothing has focus. Android sees to both itself.
 */
internal expect val desktopPlatform: Boolean

/** [desktopPlatform]; a test provides the other platform's. */
internal val LocalDesktopApp: ProvidableCompositionLocal<Boolean> = staticCompositionLocalOf { desktopPlatform }

private data class FocusVisibilityElement(val visibility: FocusVisibility, val tv: Boolean, val pointerMoves: Boolean) :
    ModifierNodeElement<FocusVisibilityNode>() {
    override fun create() = FocusVisibilityNode(visibility, tv, pointerMoves)

    override fun update(node: FocusVisibilityNode) {
        node.tv = tv
        node.pointerMoves = pointerMoves
        node.bind(visibility)
    }
}

private class FocusVisibilityNode(private var visibility: FocusVisibility, var tv: Boolean, var pointerMoves: Boolean) :
    Modifier.Node(),
    KeyInputModifierNode,
    PointerInputModifierNode,
    CompositionLocalConsumerModifierNode {
    private var pointerAt = Offset.Unspecified

    override fun onAttach() {
        if (currentValueOf(LocalDesktopApp)) visibility.inputMode = currentValueOf(LocalInputModeManager)
    }

    override fun onDetach() {
        visibility.inputMode = null
    }

    fun bind(visibility: FocusVisibility) {
        if (visibility === this.visibility) return
        onDetach()
        this.visibility = visibility
        if (isAttached) onAttach()
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (event.requestsFocusNavigation(tv) { visibility.arrowOwner?.owns?.invoke(it) == true }) visibility.reportNonPointerInput()
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial || (tv && !currentValueOf(LocalDesktopApp))) return
        val at = pointerEvent.changes.firstOrNull()?.position ?: return
        when (pointerEvent.type) {
            PointerEventType.Press -> visibility.visible = false
            // Compose moves a resting mouse itself as a list scrolls under it: not the user's move.
            PointerEventType.Move, PointerEventType.Enter -> {
                if (pointerMoves && pointerAt != Offset.Unspecified && at != pointerAt) visibility.visible = false
            }
        }
        pointerAt = at
    }

    override fun onCancelPointerInput() = Unit
}

/**
 * Keeps a focused text field in view above the on-screen [keyboard], for which the app pads its content: the field's
 * nearest scrolling parent brings it back as the keyboard comes up or changes height.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun Modifier.inViewAboveKeyboard(keyboard: WindowInsets = WindowInsets.ime): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val density = LocalDensity.current
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, keyboard, density) {
        if (!focused) return@LaunchedEffect
        snapshotFlow { keyboard.getBottom(density) }.collectLatest { height ->
            if (height <= 0) return@collectLatest
            // The next frame: laid out for this height.
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    return bringIntoViewRequester(requester).onFocusChanged { focused = it.isFocused }
}

/**
 * A text field's on-screen keyboard where it waits for Select (Android TV): focus alone doesn't raise the keyboard,
 * which would take the remote's keys. Select does (not a hardware keyboard's Enter), and so does a click on the field or
 * a hardware keyboard's first character or Backspace ([remoteLeavesField]), until focus leaves the field or the keyboard is
 * put away. Elsewhere the field is always editable. Give it [readOnly], and [modifier] before its own key handling.
 */
@Stable
public class KeyboardOnSelect internal constructor(waitsForSelect: Boolean) {
    private var typing by mutableStateOf(!waitsForSelect)
    private var keyboardShown by mutableStateOf(false)
    private var focused = false

    public val readOnly: Boolean get() = !typing

    /** The keyboard Select raised is up: it takes the next Back. */
    public val keyboardUp: Boolean get() = typing && keyboardShown

    /** Makes the field editable now, as Select would. */
    public fun startTyping() {
        typing = true
    }

    public val modifier: Modifier = if (!waitsForSelect) {
        Modifier
    } else {
        Modifier
            .onFocusChanged {
                focused = it.isFocused
                if (!focused) typing = false
            }
            .onPreviewKeyEvent { event ->
                val select = event.key == Key.DirectionCenter || event.key == Key.ButtonA ||
                    ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.fromKeyboard())
                if (typing || !select) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) typing = true
                true
            }
            // Only watched, until after the field has taken the click: it gives the field focus and places the cursor.
            .pointerInput(this) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (awaitClick(down) && focused) typing = true
                }
            }
    }

    /** Put away, the field waits for Select again. */
    internal fun keyboardVisible(visible: Boolean) {
        if (keyboardShown && !visible) typing = false
        keyboardShown = visible
    }
}

/**
 * Whether the press that began with [down], in the event's initial pass, ends as a click: one pointer that stays within
 * the bounds and the touch slop, none of whose events is taken around this element (a parent that scrolls, a cancelled
 * press). What the element itself consumes, its down and up among it, doesn't count.
 */
private suspend fun AwaitPointerEventScope.awaitClick(down: PointerInputChange): Boolean {
    var event = currentEvent
    while (true) {
        val change = event.changes.singleOrNull() ?: return false
        if (change.isConsumed || change.isOutOfBounds(size, extendedTouchPadding)) return false
        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return false
        // The main pass reaches the element's content first and its parents last.
        val consumedInside = awaitPointerEvent(PointerEventPass.Main).changes.any { it.isConsumed }
        val consumed = awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }
        if (consumed && !consumedInside) return false
        if (!change.pressed) return true
        event = awaitPointerEvent(PointerEventPass.Initial)
    }
}

/** [waitsForSelect]: by default with a remote on Android; a desktop's hardware keyboard types at once. */
@Composable
public fun rememberKeyboardOnSelect(waitsForSelect: Boolean = primaryInput() == PrimaryInput.Remote && !LocalDesktopApp.current): KeyboardOnSelect {
    val keyboard = remember(waitsForSelect) { KeyboardOnSelect(waitsForSelect) }
    if (waitsForSelect) {
        val visible = LocalSoftKeyboardShown.current?.invoke() ?: keyboardShows()
        LaunchedEffect(keyboard, visible) { keyboard.keyboardVisible(visible) }
    }
    return keyboard
}

/** Whether the on-screen keyboard shows, for an app that draws its own; null: the platform's. Read in composition. */
public val LocalSoftKeyboardShown: ProvidableCompositionLocal<(() -> Boolean)?> = staticCompositionLocalOf { null }

@Composable
internal expect fun keyboardShows(): Boolean

/**
 * A single-line text field a remote ([PrimaryInput.Remote]) can always leave: with Left and Right wherever the cursor
 * is while it waits for Select ([keyboard]), else past the text's end or start, and with Up and Down. Compose does so
 * only for D-pad devices, not for a keyboard's or injected keys. Place it after the field's own key handling.
 *
 * What a hardware keyboard types or deletes with Backspace while the field waits for Select changes its text, and the
 * field waits no longer. Give it the field's own [inputTransformation], which that change goes through too.
 */
@Composable
public fun Modifier.remoteLeavesField(state: TextFieldState, keyboard: KeyboardOnSelect, inputTransformation: InputTransformation? = null): Modifier {
    if (primaryInput() != PrimaryInput.Remote) return this
    val focusManager = LocalFocusManager.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // The field as it is composed: it takes no text until the composition after [KeyboardOnSelect.startTyping].
    val fieldReadOnly by rememberUpdatedState(keyboard.readOnly)
    return onPreviewKeyEvent { event ->
        val typed = if (fieldReadOnly) event.typedText() else null
        if (typed != null) {
            keyboard.startTyping()
            state.type(typed, inputTransformation)
            return@onPreviewKeyEvent true
        }
        if (fieldReadOnly && event.isTypedBackspace() && state.selection.max > 0) {
            keyboard.startTyping()
            state.type("", inputTransformation, from = state.backspaceStart())
            return@onPreviewKeyEvent true
        }
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val selection = state.selection
        val atStart = selection.collapsed && selection.start == 0
        val atEnd = selection.collapsed && selection.end == state.text.length
        when (event.key) {
            Key.DirectionUp, Key.DirectionDown -> {
                focusManager.moveFocus(if (event.key == Key.DirectionUp) FocusDirection.Up else FocusDirection.Down)
                true
            }
            Key.DirectionRight, Key.DirectionLeft -> {
                val right = event.key == Key.DirectionRight
                val toward = if (right) FocusDirection.Right else FocusDirection.Left
                if (keyboard.readOnly) {
                    focusManager.moveFocus(toward)
                    true
                } else {
                    (if (right != rtl) atEnd else atStart) && focusManager.moveFocus(toward)
                }
            }
            else -> false
        }
    }
}

/**
 * Replaces the selection, or what lies between [from] and its end, with [text], the cursor after it, through
 * [transformation] as the field's own typing goes.
 */
private fun TextFieldState.type(text: String, transformation: InputTransformation?, from: Int = selection.min) = edit {
    replace(from, selection.max, text)
    selection = TextRange(from + text.length)
    transformation?.run { transformInput() }
}

/** Where what Backspace deletes starts: the selection, else the character before the cursor, a surrogate pair whole. */
private fun TextFieldState.backspaceStart(): Int {
    val cursor = selection.min
    if (!selection.collapsed || cursor == 0) return cursor
    val pair = cursor > 1 && text[cursor - 1].isLowSurrogate() && text[cursor - 2].isHighSurrogate()
    return cursor - if (pair) 2 else 1
}

/**
 * Tells [onChange] the text of a field that keeps its own ([state]) after each change, not the text it starts with. A
 * field over a String loses text on Android TV, whose keyboard deletes it and types it back in one frame.
 */
@Composable
public fun OnTextChange(state: TextFieldState, onChange: (String) -> Unit) {
    val current by rememberUpdatedState(onChange)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.drop(1).collect { current(it) } }
}

/**
 * Left and Right move a slider's [value] by 5 % of [range] a press (Material's own keys: 1 %), each a whole change; Up
 * and Down stay with focus. Place it before the slider.
 */
@Composable
public fun Modifier.sliderKeys(value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    return onPreviewKeyEvent { event ->
        val up = when (event.key) {
            Key.DirectionRight -> !rtl
            Key.DirectionLeft -> rtl
            else -> return@onPreviewKeyEvent false
        }
        if (event.type == KeyEventType.KeyDown) {
            val step = (range.endInclusive - range.start) * SLIDER_KEY_STEP
            change((current + if (up) step else -step).coerceIn(range))
        }
        true
    }
}

private const val SLIDER_KEY_STEP = 0.05f
