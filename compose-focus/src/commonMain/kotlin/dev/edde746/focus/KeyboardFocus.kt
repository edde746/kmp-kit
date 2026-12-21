package dev.edde746.focus

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Whether focus is drawn ("focus-visible", as browsers do): from a key press that moves through the app by focus
 * (keyboard, D-pad, remote) until the next press of a mouse button or a touch, which hides it again until the next such
 * key. Focus itself stays where it is either way, so the next key moves on from it. Phones, tablets and the desktop app
 * start hidden: focus a screen places at launch (its first card) shows only once the user reaches for the keys, also
 * where Android's window starts outside touch mode (keys the system took before the app started); TV starts visible.
 */
@Stable
public class FocusVisibility(initial: Boolean) {
    public var visible: Boolean by mutableStateOf(initial)
        internal set

    /** The focused element that takes the arrows itself ([ownsArrows]), asked per arrow; null where none does. */
    internal var arrowOwner: ((Key) -> Boolean)? = null

    /**
     * Puts Compose's input mode back to Keyboard and counts the input ([keyboardInputs]), while [trackFocusVisibility]
     * is attached.
     */
    internal var keyboardMode: (() -> Unit)? = null

    /**
     * How many inputs of the app's own, on the desktop, came while Compose wasn't in touch mode: keys that reached the
     * focused element ([trackFocusVisibility] sees them, once it has ended touch mode itself, or the window did on the
     * key's way, as compose-dcomp's does on every key), and input reported to [reportNonPointerInput]. A key that reached
     * no element counts none, nor does one that left touch mode on (a keyboard's Enter where only [trackFocusVisibility]
     * ends it), nor Compose's own Tab with no element focused, which ends touch mode and then focuses the window's first
     * element ([RestoreFocus]).
     */
    internal var keyboardInputs = 0

    /**
     * Input that moves focus without a key event of the window's own (a game controller the app reads itself): focus
     * shows, as for a key.
     */
    public fun reportNonPointerInput() {
        visible = true
        keyboardMode?.invoke()
    }
}

/** The app's [FocusVisibility] ([trackFocusVisibility] keeps it); visible where none is provided. */
public val LocalFocusVisibility: ProvidableCompositionLocal<FocusVisibility> = staticCompositionLocalOf { FocusVisibility(true) }

/** Whether a focused element shows its focus now: [LocalFocusVisibility], and never in Android's touch mode. */
@Composable
public fun isFocusVisible(): Boolean = LocalInputModeManager.current.inputMode != InputMode.Touch && LocalFocusVisibility.current.visible

/** [isFocusVisible] for a modifier node, read where it draws or collects. */
internal fun CompositionLocalConsumerModifierNode.focusShown(): Boolean =
    currentValueOf(LocalInputModeManager).inputMode != InputMode.Touch && currentValueOf(LocalFocusVisibility).visible

/**
 * Whether this key press asks to move through the app by focus, so focus starts to show: a key-down of Tab, the
 * context-menu key, Select (a D-pad's centre, a controller's A), a remote's Enter (and a keyboard's on [tv], whose
 * remotes may send Enter as a keyboard), a Back key (a remote's Escape too), or an arrow the focused element doesn't
 * take itself ([ownsArrow]). A keyboard's Enter and Escape only act on what has focus (activate, dismiss), and typed
 * text is the text field's, so focus stays hidden and the mouse cursor shown.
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
 * Whether this key comes from a full (alphabetic) keyboard: on Android a physical keyboard, not a remote, a D-pad, a
 * game controller or the system's injected keys; on the desktop every key.
 */
internal expect fun KeyEvent.fromKeyboard(): Boolean

/** Whether this is the key that opens a context menu ([Key.Menu]; on Android TV a controller's X or Y too). */
internal expect fun KeyEvent.isContextMenuKey(): Boolean

/**
 * Marks the element as taking [owns] arrows itself while it has focus (a player's video seeking with Left and Right, a
 * slider, a seek bar): those arrows don't show focus ([trackFocusVisibility]). An arrow it leaves to focus moves still
 * does.
 */
@Composable
public fun Modifier.ownsArrows(owns: (Key) -> Boolean): Modifier {
    val visibility = LocalFocusVisibility.current
    val current by rememberUpdatedState(owns)
    val owner = remember { { key: Key -> current(key) } }
    DisposableEffect(visibility) { onDispose { if (visibility.arrowOwner === owner) visibility.arrowOwner = null } }
    return onFocusChanged {
        if (it.isFocused) visibility.arrowOwner = owner else if (visibility.arrowOwner === owner) visibility.arrowOwner = null
    }
}

/**
 * [indication] (an app's [androidx.compose.foundation.LocalIndication]: its theme's ripple) with its focus layer shown
 * only while focus shows ([isFocusVisible]), as this library's focus looks; its press, hover and drag layers as they
 * are. A card focused where its screen placed focus, or still focused after a tap or a click, isn't lit by it.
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

/**
 * [source]'s interactions with its focus passed on only while [shown]: focus that shows later is passed on then, and
 * focus that stops showing ends with an [FocusInteraction.Unfocus], so nothing stays lit.
 */
private class FocusVisibleInteractions(private val source: InteractionSource, private val shown: () -> Boolean) : InteractionSource {
    override val interactions: Flow<Interaction> = channelFlow {
        // The source's focus, and the one passed on. Both collections run on the node's (main) thread.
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
 * Keeps [visibility] with the input: a key press asking to move through the app by focus (Tab, an arrow, Select, Back,
 * a remote's Enter; not a keyboard's Enter or Escape, not typing, not an arrow the focused element owns: [ownsArrows])
 * shows focus, a mouse or touch press hides it. Place it once around the app's content; it only watches (every key and
 * press still reaches the elements under it). On the desktop such a key also puts Compose's [InputMode] back to
 * Keyboard ([desktopApp]), as does [FocusVisibility.reportNonPointerInput].
 *
 * [tv]: the app is in its 10-foot layout. A keyboard's Enter then shows focus too (a remote may send it as a keyboard),
 * and on Android TV pointer input never hides focus: the system synthesizes it (a remote's or a box's pointer or
 * air-mouse mode) while the remote stays the input, and nothing would bring focus back until the next key. A desktop
 * in a 10-foot layout has a real mouse, which hides focus as elsewhere.
 *
 * [hiddenCursor]: the cursor that draws nothing, as the app's window host has it (compose-dcomp's
 * `Win32PointerIcons.None`). Given, on the desktop the mouse cursor turns to it over the app while focus shows (a click
 * still lands), and moving the mouse hides focus again, as a press does, bringing the cursor back. Null by default: it
 * changes the cursor of the whole window the app fills.
 */
@Composable
public fun Modifier.trackFocusVisibility(visibility: FocusVisibility, tv: Boolean, hiddenCursor: PointerIcon? = null): Modifier {
    // One element whatever the visibility, its icon changing in place: an element removed from the window's root while
    // a press is down (the press that hides focus) cancels that press, and the click would be lost.
    val cursor = if (hiddenCursor != null && desktopApp) {
        val visible = visibility.visible
        Modifier.pointerHoverIcon(if (visible) hiddenCursor else PointerIcon.Default, overrideDescendants = visible)
    } else {
        Modifier
    }
    return this then FocusVisibilityElement(visibility, tv, hiddenCursor != null) then cursor
}

/**
 * Whether this is a desktop JVM app (Windows, Linux, macOS). There Compose turns its [InputMode] Touch on every mouse
 * press and back only for a Tab it moves focus with itself, so after a click an arrow key ([arrowKeyFocus], a screen's
 * own key handling) moved focus without drawing it: a key press puts it back to Keyboard. Android leaves touch mode on a
 * hardware key itself, and keeps it for a soft keyboard's keys. With nothing focused the desktop's arrow keys reach
 * nothing ([RestoreFocus]).
 */
internal expect val desktopApp: Boolean

private data class FocusVisibilityElement(val visibility: FocusVisibility, val tv: Boolean, val pointerMoves: Boolean) :
    ModifierNodeElement<FocusVisibilityNode>() {
    override fun create() = FocusVisibilityNode(visibility, tv, pointerMoves)

    override fun update(node: FocusVisibilityNode) {
        node.visibility.keyboardMode = null
        node.visibility = visibility
        node.tv = tv
        node.pointerMoves = pointerMoves
        node.attachKeyboardMode()
    }
}

private class FocusVisibilityNode(var visibility: FocusVisibility, var tv: Boolean, var pointerMoves: Boolean) :
    Modifier.Node(),
    KeyInputModifierNode,
    PointerInputModifierNode,
    CompositionLocalConsumerModifierNode {
    private var pointerAt = Offset.Unspecified

    // Android TV keeps focus showing whatever pointer input the system synthesizes.
    private val pointerHides: Boolean get() = !tv || desktopApp

    override fun onAttach() = attachKeyboardMode()

    override fun onDetach() {
        visibility.keyboardMode = null
    }

    fun attachKeyboardMode() {
        if (!isAttached) return
        visibility.keyboardMode = {
            keyboardMode()
            countInput()
        }
    }

    private fun keyboardMode() {
        if (desktopApp && isAttached) currentValueOf(LocalInputModeManager).requestInputMode(InputMode.Keyboard)
    }

    /** The app's own input, out of touch mode now, counts ([FocusVisibility.keyboardInputs]). */
    private fun countInput() {
        if (desktopApp && isAttached && currentValueOf(LocalInputModeManager).inputMode != InputMode.Touch) visibility.keyboardInputs++
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val owner = visibility.arrowOwner
        if (event.requestsFocusNavigation(tv) { owner?.invoke(it) == true }) {
            visibility.visible = true
            keyboardMode()
        }
        countInput()
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial || !pointerHides) return
        val at = pointerEvent.changes.firstOrNull()?.position ?: return
        when (pointerEvent.type) {
            PointerEventType.Press -> visibility.visible = false
            // Compose moves a resting mouse itself as what lies under it changes (a list scrolled by the keys): only
            // a move to somewhere else is the user's.
            PointerEventType.Move, PointerEventType.Enter -> {
                if (pointerMoves && pointerAt != Offset.Unspecified && at != pointerAt) visibility.visible = false
            }
        }
        pointerAt = at
    }

    override fun onCancelPointerInput() = Unit
}

/**
 * Keeps a text field in view while it has focus and the on-screen keyboard comes up (or changes height): the app pads
 * its content for the keyboard, so the screen's scrolling area shrinks above it, and a field that ends up below that
 * edge (a TV's keyboard over the lower half of a centred page, a field low on a phone's page) is scrolled back into
 * view by its nearest scrolling parent. [keyboard] is the keyboard's height in pixels (the window's IME inset).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun Modifier.inViewAboveKeyboard(keyboard: Int = WindowInsets.ime.getBottom(LocalDensity.current)): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, keyboard) {
        if (!focused || keyboard <= 0) return@LaunchedEffect
        // The next frame: the layout has taken this keyboard height by then.
        withFrameNanos { }
        requester.bringIntoView()
    }
    return bringIntoViewRequester(requester).onFocusChanged { focused = it.isFocused }
}

/**
 * A text field's on-screen keyboard where it waits for Select (Android TV): the field takes focus (a screen or an
 * editor opening on it, a remote passing over it) without raising the keyboard, which would take the remote's keys;
 * Select (a D-pad's centre, a controller's A, a remote's Enter; a hardware keyboard's Enter goes to the field) raises
 * it, and the field stays editable until focus leaves it or the keyboard is put away (Back): the remote's Left and
 * Right then move focus again, and the next Select raises the keyboard again. A text field raises the keyboard as it
 * takes focus, and with [androidx.compose.foundation.text.KeyboardOptions.showKeyboardOnFocus] off only on a tap, never
 * on a remote's Select, so there the field is [readOnly] (no input session, so no keyboard) until Select. Elsewhere the
 * field is always editable. Give the field [readOnly], and [modifier] before its own key handling.
 */
@Stable
public class KeyboardOnSelect internal constructor(waitsForSelect: Boolean) {
    private var typing by mutableStateOf(!waitsForSelect)
    private var keyboardShown by mutableStateOf(false)

    /** The field's `readOnly`: where it waits for Select, until Select. */
    public val readOnly: Boolean get() = !typing

    /**
     * Where the field waits for Select, whether its on-screen keyboard is up (raised by Select, and showing): the
     * keyboard takes the next Back to put itself away.
     */
    public val keyboardUp: Boolean get() = typing && keyboardShown

    /** Makes the field editable now, as Select would: a field the app gives focus to for typing (a new row's name). */
    public fun startTyping() {
        typing = true
    }

    /** The field's key handling, before its own. */
    public val modifier: Modifier = if (!waitsForSelect) {
        Modifier
    } else {
        Modifier
            .onFocusChanged { if (!it.isFocused) typing = false }
            .onPreviewKeyEvent { event ->
                val select = event.key == Key.DirectionCenter || event.key == Key.ButtonA ||
                    ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.fromKeyboard())
                if (typing || !select) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) typing = true
                true
            }
    }

    /** The window's on-screen keyboard came up or went away: put away, the field waits for Select again. */
    internal fun keyboardVisible(visible: Boolean) {
        if (keyboardShown && !visible) typing = false
        keyboardShown = visible
    }
}

/**
 * A text field's [KeyboardOnSelect]. [waitsForSelect]: the field waits for Select before it takes typing; by default
 * where a remote is the input ([PrimaryInput.Remote]) on Android, whose on-screen keyboard would take the remote's keys.
 * Not on the desktop, where a hardware keyboard types straight away.
 */
@Composable
public fun rememberKeyboardOnSelect(waitsForSelect: Boolean = primaryInput() == PrimaryInput.Remote && !desktopApp): KeyboardOnSelect {
    val keyboard = remember(waitsForSelect) { KeyboardOnSelect(waitsForSelect) }
    if (waitsForSelect) {
        val visible = LocalSoftKeyboardShown.current?.invoke() ?: keyboardShows()
        LaunchedEffect(keyboard, visible) { keyboard.keyboardVisible(visible) }
    }
    return keyboard
}

/**
 * Whether the window's on-screen keyboard shows, for an app that draws its own (a 10-foot desktop layout's): read in
 * composition, from snapshot state. Null (the default): the platform's, on Android the IME's visibility (which a
 * keyboard drawn over the app without giving the window an inset, the Fire TV's, reports too); the desktop has none.
 */
public val LocalSoftKeyboardShown: ProvidableCompositionLocal<(() -> Boolean)?> = staticCompositionLocalOf { null }

/** The platform's on-screen keyboard shows ([LocalSoftKeyboardShown]'s default). */
@Composable
internal expect fun keyboardShows(): Boolean

/**
 * A single-line text field a remote can always leave ([PrimaryInput.Remote]): while it waits for Select ([keyboard], the
 * field's [KeyboardOnSelect]: not yet pressed, or its keyboard put away) Left and Right move focus wherever the cursor
 * is; while it types, Right with the cursor at the text's end goes on to the next control and Left with it at the start
 * to the one before (the other way round in a right-to-left layout), and within the text they move the cursor. Up and
 * Down move focus that way, else do nothing: a single-line field moves its cursor to the text's start on Up and to its
 * end on Down, and a cursor at the start keeps Right inside the text. Compose's text fields move focus for a D-pad
 * device's arrows themselves, but keep a virtual device's (the system's injected keys, a test tool's) and a keyboard's
 * for the cursor, also while the field is read-only: a Fire TV's field, its cursor put at the start by the keyboard as
 * it closed, kept Right, and a TV emulator's field, its keyboard put away by Back, kept Left. Elsewhere the arrows are
 * the field's. [state] is the field's text and cursor, read as each key comes; place it after the field's own key
 * handling, which comes first.
 */
@Composable
public fun Modifier.remoteLeavesField(state: TextFieldState, keyboard: KeyboardOnSelect): Modifier {
    if (primaryInput() != PrimaryInput.Remote) return this
    val focusManager = LocalFocusManager.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return onPreviewKeyEvent { event ->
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
 * Tells [onChange] the text of a field that keeps its own ([state]) after each change (an edit, or text set from code),
 * not the text it starts with: for a store that hears each change. Text fields keep their text in a [TextFieldState],
 * which takes each of a keyboard's edits as it comes. A field over a String or a TextFieldValue drops an edit that
 * leaves its text as the last frame drew it: Android TV's keyboard (the SHIELD's) deletes a field's text and types it
 * back as it comes up, two edits in one frame, and such a field ended empty.
 */
@Composable
public fun OnTextChange(state: TextFieldState, onChange: (String) -> Unit) {
    val current by rememberUpdatedState(onChange)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.drop(1).collect { current(it) } }
}

/**
 * A slider without steps, moved by keys: Left and Right (the other way round right to left) move [value] by 5 % of
 * [range], clamped, each press a whole change ([onChange]: kept, as a drag's end is), and a key held down repeats it.
 * Material's own keys move 1 %. Up and Down stay with focus. Place it before the slider.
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

/** How far a press of [sliderKeys] moves a slider, of its range. */
private const val SLIDER_KEY_STEP = 0.05f
