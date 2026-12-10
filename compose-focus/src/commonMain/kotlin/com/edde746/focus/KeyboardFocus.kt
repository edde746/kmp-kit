package com.edde746.focus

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
import androidx.compose.runtime.LaunchedEffect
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
 * Whether focus is drawn ("focus-visible", as browsers do): from a key press (keyboard, D-pad, remote) until the next
 * press of a mouse button or a touch, which hides it again until the next key. Focus itself stays where it is either
 * way, so the next key moves on from it. Phones, tablets and the desktop app start hidden: focus a screen places at
 * launch (its first card) shows only once the user reaches for the keys, also where Android's window starts outside
 * touch mode (keys the system took before the app started); TV starts visible.
 */
@Stable
class FocusVisibility(initial: Boolean) {
    var visible by mutableStateOf(initial)
        internal set
}

/** The app's [FocusVisibility] ([trackFocusVisibility] keeps it); visible where none is provided. */
val LocalFocusVisibility = staticCompositionLocalOf { FocusVisibility(true) }

/** Whether a focused element shows its focus now: [LocalFocusVisibility], and never in Android's touch mode. */
@Composable
fun isFocusVisible(): Boolean = LocalInputModeManager.current.inputMode != InputMode.Touch && LocalFocusVisibility.current.visible

/** [isFocusVisible] for a modifier node, read where it draws or collects. */
internal fun CompositionLocalConsumerModifierNode.focusShown(): Boolean =
    currentValueOf(LocalInputModeManager).inputMode != InputMode.Touch && currentValueOf(LocalFocusVisibility).visible

/**
 * [indication] (an app's [androidx.compose.foundation.LocalIndication]: its theme's ripple) with its focus layer shown
 * only while focus shows ([isFocusVisible]), as this library's focus looks; its press, hover and drag layers as they
 * are. A card focused where its screen placed focus, or still focused after a tap or a click, isn't lit by it.
 */
data class FocusVisibleIndication(val indication: IndicationNodeFactory) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusVisibleIndicationNode(interactionSource, indication)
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
 * Keeps [visibility] with the input: a key press shows focus, a mouse or touch press hides it, except on Android TV
 * ([tv]), where the system synthesizes pointer input (a remote's or a box's pointer or air-mouse mode) while the remote
 * stays the input, and nothing would bring focus back until the next key. Place it once around the app's content; it
 * only watches (every key and press still reaches the elements under it). On desktop a key press also puts Compose's
 * [InputMode] back to Keyboard ([desktopApp]).
 */
fun Modifier.trackFocusVisibility(visibility: FocusVisibility, tv: Boolean): Modifier = this then FocusVisibilityElement(visibility, tv)

/**
 * Whether this is a desktop JVM app (Windows, Linux, macOS). There Compose turns its [InputMode] Touch on every mouse
 * press and back only for a Tab it moves focus with itself, so after a click an arrow key ([arrowKeyFocus], a screen's
 * own key handling) moved focus without drawing it: a key press puts it back to Keyboard. Android leaves touch mode on a
 * hardware key itself, and keeps it for a soft keyboard's keys. With nothing focused the desktop's arrow keys reach
 * nothing ([RestoreFocus]).
 */
internal expect val desktopApp: Boolean

private data class FocusVisibilityElement(val visibility: FocusVisibility, val tv: Boolean) : ModifierNodeElement<FocusVisibilityNode>() {
    override fun create() = FocusVisibilityNode(visibility, tv)

    override fun update(node: FocusVisibilityNode) {
        node.visibility = visibility
        node.tv = tv
    }
}

private class FocusVisibilityNode(var visibility: FocusVisibility, var tv: Boolean) :
    Modifier.Node(),
    KeyInputModifierNode,
    PointerInputModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        visibility.visible = true
        if (desktopApp) currentValueOf(LocalInputModeManager).requestInputMode(InputMode.Keyboard)
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (!tv && pass == PointerEventPass.Initial && pointerEvent.type == PointerEventType.Press) visibility.visible = false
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
fun Modifier.inViewAboveKeyboard(keyboard: Int = WindowInsets.ime.getBottom(LocalDensity.current)): Modifier {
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
 * A text field's on-screen keyboard on TV, where it waits for Select: the field takes focus (a screen or an editor
 * opening on it, a remote passing over it) without raising the keyboard, which would take the remote's keys; Select
 * (Enter, a gamepad's A) raises it, and the field stays editable until focus leaves it or the keyboard is put away
 * (Back): the remote's Left and Right then move focus again, and the next Select raises the keyboard again. A text field
 * raises the keyboard as it takes focus, and with [androidx.compose.foundation.text.KeyboardOptions.showKeyboardOnFocus]
 * off only on a tap, never on a remote's Select, so on TV the field is [readOnly] (no input session, so no keyboard)
 * until Select. Elsewhere the field is always editable. Give the field [readOnly], and [modifier] before its own key
 * handling.
 */
@Stable
class KeyboardOnSelect internal constructor(tv: Boolean) {
    private var typing by mutableStateOf(!tv)
    private var keyboardShown = false

    /** The field's `readOnly`: on TV, until Select. */
    val readOnly: Boolean get() = !typing

    val modifier: Modifier = if (!tv) {
        Modifier
    } else {
        Modifier
            .onFocusChanged { if (!it.isFocused) typing = false }
            .onPreviewKeyEvent { event ->
                val select = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.ButtonA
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

/** A text field's [KeyboardOnSelect]: it waits for Select where a remote is the input ([PrimaryInput.Remote]). */
@Composable
fun rememberKeyboardOnSelect(): KeyboardOnSelect {
    val tv = LocalPrimaryInput.current == PrimaryInput.Remote
    val keyboard = remember(tv) { KeyboardOnSelect(tv) }
    if (tv) {
        val visible = keyboardShows()
        LaunchedEffect(keyboard, visible) { keyboard.keyboardVisible(visible) }
    }
    return keyboard
}

/**
 * Whether the window's on-screen keyboard shows: on Android the IME's visibility, which a keyboard drawn over the app
 * without giving the window an inset (the Fire TV's) reports too. The desktop has none.
 */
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
fun Modifier.remoteLeavesField(state: TextFieldState, keyboard: KeyboardOnSelect): Modifier {
    if (LocalPrimaryInput.current != PrimaryInput.Remote) return this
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
fun OnTextChange(state: TextFieldState, onChange: (String) -> Unit) {
    val current by rememberUpdatedState(onChange)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.drop(1).collect { current(it) } }
}
