package dev.edde746.focus

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Focus shows from a key that moves through the app by focus until a press of the mouse or a touch (or, with the cursor
 * hidden, a move of the mouse). A text field that waits for Select takes the remote's keys only from Select on, and
 * again once its on-screen keyboard is put away. A slider moves by a twentieth of its range a key.
 */
@OptIn(ExperimentalTestApi::class)
class KeyboardFocusTest {
    private val visibility = FocusVisibility(initial = false)
    private lateinit var keyboard: KeyboardOnSelect
    private val first = FocusRequester()
    private val video = FocusRequester()
    private val field = FocusRequester()
    private var clicks = 0

    @Test
    fun anArrowOrTabShowsFocus() = runComposeUiTest {
        app()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        assertTrue(visibility.visible)
        visibility.visible = false
        onRoot().performKeyInput { pressKey(Key.Tab) }
        assertTrue(visibility.visible)
    }

    /** The context-menu key opens a menu over what has focus: focus shows. */
    @Test
    fun theMenuKeyShowsFocus() = runComposeUiTest {
        app()
        onRoot().performKeyInput { pressKey(Key.Menu) }
        assertTrue(visibility.visible)
    }

    /** A keyboard's Enter and Escape act on what has focus (activate, dismiss) and typing is the field's: focus stays hidden. */
    @Test
    fun aKeyboardsEnterEscapeOrLetterDoesNotShowFocus() = runComposeUiTest {
        app()
        onRoot().performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.NumPadEnter)
            pressKey(Key.Escape)
            pressKey(Key.A)
        }
        assertFalse(visibility.visible)
    }

    /** In a 10-foot layout a remote may send its Enter as a keyboard's: it shows focus. */
    @Test
    fun aKeyboardsEnterInATenFootLayoutShowsFocus() = runComposeUiTest {
        app(tv = true)
        onRoot().performKeyInput { pressKey(Key.Enter) }
        assertTrue(visibility.visible)
    }

    @Test
    fun onlyAKeyGoingDownShowsFocus() = runComposeUiTest {
        app()
        onRoot().performKeyInput { keyDown(Key.DirectionDown) }
        assertTrue(visibility.visible)
        onRoot().performMouseInput { click(Offset(40f, 40f)) }
        onRoot().performKeyInput { keyUp(Key.DirectionDown) }
        assertFalse(visibility.visible)
    }

    /** A video that seeks with the arrows: they don't show focus. */
    @Test
    fun anElementThatOwnsTheArrowsKeepsThemFromShowingFocus() = runComposeUiTest {
        app()
        runOnIdle { video.requestFocus() }
        onRoot().performKeyInput {
            pressKey(Key.DirectionLeft)
            pressKey(Key.DirectionUp)
        }
        assertFalse(visibility.visible)
    }

    @Test
    fun anElementCanOwnOneAxisAndLeaveTheOtherToFocus() = runComposeUiTest {
        app(ownsVertical = false)
        runOnIdle { video.requestFocus() }
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        assertFalse(visibility.visible)
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        assertTrue(visibility.visible)
    }

    /** A game controller the app reads itself moves focus without a key event of the window's: focus shows. */
    @Test
    fun inputTheAppReadsItselfShowsFocus() = runComposeUiTest {
        app()
        runOnIdle { visibility.reportNonPointerInput() }
        assertTrue(visibility.visible)
    }

    @Test
    fun aPointerPressHidesFocus() = runComposeUiTest {
        app()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("First").performMouseInput { click() }
        runOnIdle { assertFalse(visibility.visible) }
    }

    /** A desktop in a 10-foot layout has a real mouse: its press hides focus, as elsewhere. */
    @Test
    fun aDesktopInATenFootLayoutHidesFocusOnAPointerPress() = runComposeUiTest {
        app(tv = true)
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("First").performMouseInput { click() }
        runOnIdle { assertFalse(visibility.visible) }
    }

    /** Without the cursor hidden, a mouse that only moves leaves focus showing. */
    @Test
    fun aMouseMovingLeavesFocusShowingWithTheCursorShown() = runComposeUiTest {
        app()
        onRoot().performMouseInput { moveTo(Offset(5f, 5f)) }
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onRoot().performMouseInput { moveTo(Offset(40f, 40f)) }
        assertTrue(visibility.visible)
    }

    /** With the cursor hidden while focus shows, moving the mouse hides focus (and brings the cursor back). */
    @Test
    fun withTheCursorHiddenTheMouseMovingHidesFocus() = runComposeUiTest {
        app(hiddenCursor = PointerIcon.Crosshair)
        onRoot().performMouseInput { moveTo(Offset(5f, 5f)) }
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        assertTrue(visibility.visible)
        onRoot().performMouseInput { moveTo(Offset(40f, 40f)) }
        assertFalse(visibility.visible)
    }

    /** The press that hides focus (and shows the cursor again) still clicks once let go, frames later. */
    @Test
    fun aPressThatHidesFocusStillClicks() = runComposeUiTest {
        app(hiddenCursor = PointerIcon.Crosshair)
        onRoot().performMouseInput { moveTo(Offset(20f, 20f)) }
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        assertTrue(visibility.visible)
        onRoot().performMouseInput { press() }
        waitForIdle()
        assertFalse(visibility.visible)
        onRoot().performMouseInput { release() }
        waitForIdle()
        assertEquals(1, clicks)
    }

    /**
     * Back puts the keyboard away (a Fire TV's drawn over the app): the field waits for Select again, so the remote's
     * Left and Right move focus rather than the cursor, and the next Select raises the keyboard again.
     */
    @Test
    fun aFieldWaitsForSelectAgainOnceItsKeyboardIsPutAway() = runComposeUiTest {
        var shown by mutableStateOf(false)
        waitingField(keyboardShown = { shown })
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertTrue(keyboard.readOnly) }

        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
        runOnIdle { assertFalse(keyboard.readOnly) }
        shown = true
        runOnIdle { assertTrue(keyboard.keyboardUp) }
        shown = false
        runOnIdle {
            assertFalse(keyboard.keyboardUp)
            assertTrue(keyboard.readOnly, "the field still takes the remote's keys with its keyboard put away")
        }

        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /** The keyboard is up from Select while it shows, not while the field only has focus with a keyboard shown. */
    @Test
    fun theKeyboardIsUpOnlyOnceSelectRaisedIt() = runComposeUiTest {
        waitingField(keyboardShown = { true })
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertFalse(keyboard.keyboardUp) }
        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
        runOnIdle { assertTrue(keyboard.keyboardUp) }
    }

    /** A hardware keyboard's Enter goes to the field (a form's submit): it doesn't raise the on-screen keyboard. */
    @Test
    fun aKeyboardsEnterDoesNotStartTyping() = runComposeUiTest {
        waitingField()
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertTrue(keyboard.readOnly) }
    }

    @Test
    fun aGamepadsAStartsTyping() = runComposeUiTest {
        waitingField()
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput { pressKey(Key.ButtonA) }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /** A field the app gives focus to for typing (a new row's name) is editable without Select. */
    @Test
    fun startTypingMakesTheFieldEditable() = runComposeUiTest {
        waitingField()
        onNodeWithTag("field").requestFocus()
        runOnIdle { keyboard.startTyping() }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /**
     * A remote's field waiting for Select (as it took focus, or its keyboard put away) leaves with Left and Right
     * wherever its cursor is, the cursor left where it was; typing, the arrows move the cursor within the text.
     */
    @Test
    fun aRemotesFieldWaitingForSelectLeavesWithLeftAndRight() = runComposeUiTest {
        val text = TextFieldState("Text")
        setContent {
            Remote {
                Row {
                    Button("Before", modifier = Modifier.testTag("before"))
                    keyboard = rememberKeyboardOnSelect(waitsForSelect = true)
                    BasicTextField(text, Modifier.then(keyboard.modifier).remoteLeavesField(text, keyboard).testTag("field"), readOnly = keyboard.readOnly)
                    Button("After", modifier = Modifier.testTag("after"))
                }
            }
        }
        // The cursor at the text's end: Left would move it.
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithTag("before").assertIsFocused()
        runOnIdle { assertEquals(TextRange(4), text.selection) }

        // The cursor at the start: Right would move it.
        runOnIdle { text.edit { placeCursorBeforeCharAt(0) } }
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithTag("after").assertIsFocused()

        // Typing, Right moves the cursor.
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput {
            pressKey(Key.DirectionCenter)
            pressKey(Key.DirectionRight)
        }
        onNodeWithTag("field").assertIsFocused()
        runOnIdle { assertEquals(TextRange(1), text.selection) }
    }

    /** With a pointer, and on a desktop whatever its input (a hardware keyboard types there), the field types at once. */
    @Test
    fun aFieldIsEditableAtOnceOnTheDesktop() = runComposeUiTest {
        var input by mutableStateOf(PrimaryInput.Pointer)
        setContent {
            CompositionLocalProvider(LocalPrimaryInput provides input) {
                keyboard = rememberKeyboardOnSelect()
                BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).testTag("field"), readOnly = keyboard.readOnly)
            }
        }
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertFalse(keyboard.readOnly) }
        input = PrimaryInput.Remote
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    @Test
    fun theArrowsMoveASliderATwentiethOfItsRangeAPressClamped() = runComposeUiTest {
        var value by mutableFloatStateOf(0.5f)
        val slider = FocusRequester()
        setContent {
            Box(Modifier.size(100.dp).sliderKeys(value, 0f..1f) { value = it }.focusRequester(slider).focusable())
        }
        runOnIdle { slider.requestFocus() }
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        runOnIdle { assertEquals(0.55f, value, 0.0001f) }
        value = 0.02f
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        runOnIdle { assertEquals(0f, value, 0.0001f) }
    }

    @Test
    fun rightToLeftLeftMovesASliderUp() = runComposeUiTest {
        var value by mutableFloatStateOf(0.5f)
        val slider = FocusRequester()
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(Modifier.size(100.dp).sliderKeys(value, 0f..10f) { value = it }.focusRequester(slider).focusable())
            }
        }
        runOnIdle { slider.requestFocus() }
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        runOnIdle { assertEquals(1f, value, 0.0001f) }
    }

    /**
     * A button and a video (an element that takes focus itself and owns Left and Right, and Up and Down while
     * [ownsVertical]) under [trackFocusVisibility].
     */
    private fun ComposeUiTest.app(tv: Boolean = false, ownsVertical: Boolean = true, hiddenCursor: PointerIcon? = null) {
        setContent {
            CompositionLocalProvider(LocalFocusVisibility provides visibility) {
                Column(Modifier.size(400.dp).trackFocusVisibility(visibility, tv, hiddenCursor)) {
                    Button("First", { clicks++ }, Modifier.focusRequester(first))
                    Box(
                        Modifier.size(40.dp)
                            .ownsArrows { it == Key.DirectionLeft || it == Key.DirectionRight || (ownsVertical && (it == Key.DirectionUp || it == Key.DirectionDown)) }
                            .focusRequester(video)
                            .focusable(),
                    )
                }
            }
        }
        runOnIdle { first.requestFocus() }
    }

    /** A remote's text field that waits for Select, its on-screen keyboard showing while [keyboardShown]. */
    private fun ComposeUiTest.waitingField(keyboardShown: () -> Boolean = { false }) = setContent {
        CompositionLocalProvider(LocalSoftKeyboardShown provides keyboardShown) {
            Remote {
                keyboard = rememberKeyboardOnSelect(waitsForSelect = true)
                BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).focusRequester(field).testTag("field"), readOnly = keyboard.readOnly)
            }
        }
    }

    @Composable
    private fun Remote(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalPrimaryInput provides PrimaryInput.Remote, content = content)
    }
}
