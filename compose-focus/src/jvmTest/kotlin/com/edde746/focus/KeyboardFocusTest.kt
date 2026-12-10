package com.edde746.focus

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Focus shows from a key press until a press of the mouse or a touch, except on TV, where the system synthesizes pointer
 * input while the remote stays the input. A TV text field waits for Select before it takes the remote's keys, and
 * again once its on-screen keyboard is put away.
 */
@OptIn(ExperimentalTestApi::class)
class KeyboardFocusTest {
    private val visibility = FocusVisibility(initial = true)
    private lateinit var keyboard: KeyboardOnSelect

    @Test
    fun onTvAPointerPressLeavesFocusShowing() = runComposeUiTest {
        button(tv = true)
        onNodeWithText("Button").performMouseInput { click() }
        runOnIdle { assertTrue(visibility.visible, "a synthesized pointer press hid the remote's focus") }
    }

    @Test
    fun offTvAPointerPressHidesFocus() = runComposeUiTest {
        button(tv = false)
        onNodeWithText("Button").performMouseInput { click() }
        runOnIdle { assertFalse(visibility.visible) }
    }

    /**
     * Back puts the keyboard away (a Fire TV's drawn over the app): the field waits for Select again, so the remote's
     * Left and Right move focus rather than the cursor, and the next Select raises the keyboard again.
     */
    @Test
    fun onTvAFieldWaitsForSelectAgainOnceItsKeyboardIsPutAway() = runComposeUiTest {
        field()
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertTrue(keyboard.readOnly) }

        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
        runOnIdle {
            assertFalse(keyboard.readOnly)
            keyboard.keyboardVisible(true)
        }
        runOnIdle { keyboard.keyboardVisible(false) }
        runOnIdle { assertTrue(keyboard.readOnly, "the field still takes the remote's keys with its keyboard put away") }

        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    @Test
    fun onTvAGamepadsAStartsTyping() = runComposeUiTest {
        field()
        onNodeWithTag("field").requestFocus()
        onNodeWithTag("field").performKeyInput { pressKey(Key.ButtonA) }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /**
     * A TV field waiting for Select (as it took focus, or its keyboard put away) leaves with Left and Right wherever its
     * cursor is, the cursor left where it was; typing, the arrows move the cursor within the text.
     */
    @Test
    fun onTvAFieldWaitingForSelectLeavesWithLeftAndRight() = runComposeUiTest {
        val text = TextFieldState("Text")
        setContent {
            Remote {
                Row {
                    Button("Before", modifier = Modifier.testTag("before"))
                    keyboard = rememberKeyboardOnSelect()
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

    /** Away from TV ([PrimaryInput.Pointer]) the field takes typing at once. */
    @Test
    fun offTvAFieldIsEditableAtOnce() = runComposeUiTest {
        setContent {
            keyboard = rememberKeyboardOnSelect()
            BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).testTag("field"), readOnly = keyboard.readOnly)
        }
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    private fun ComposeUiTest.button(tv: Boolean) = setContent {
        Box(Modifier.trackFocusVisibility(visibility, tv = tv)) {
            Button("Button")
        }
    }

    private fun ComposeUiTest.field() = setContent {
        Remote {
            keyboard = rememberKeyboardOnSelect()
            BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).testTag("field"), readOnly = keyboard.readOnly)
        }
    }

    @Composable
    private fun Remote(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalPrimaryInput provides PrimaryInput.Remote, content = content)
    }
}
