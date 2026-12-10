package dev.edde746.focus

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

/**
 * Focus enters a screen of the back stack only while it is the one on view ([focusGate]): the screen under the one
 * pushed over it, both composed while the push lasts, takes none, asked for or moved to with the arrow keys.
 */
@OptIn(ExperimentalTestApi::class)
class FocusGateTest {
    private val play = FocusRequester()
    private var onView by mutableStateOf("player")
    private var ready by mutableStateOf(false)

    /** A grid's content arrives as a player replaces it: its first focus doesn't take the player's. */
    @Test
    fun theScreenUnderThePushedOneTakesNoFocusAsItsContentArrives() = runComposeUiTest {
        screens()
        runOnIdle { play.requestFocus() }
        onNodeWithText("Play").assertIsFocused()

        ready = true
        waitForIdle()
        onNodeWithText("Play").assertIsFocused()
        onNodeWithText("Card").assertIsNotFocused()
    }

    @Test
    fun theArrowKeysMoveFocusIntoAScreenOnlyOnView() = runComposeUiTest {
        screens()
        runOnIdle { play.requestFocus() }
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithText("Play").assertIsFocused()

        onView = "grid"
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithText("Card").assertIsFocused()
    }

    /**
     * A grid's screen (a card in its focus memory, and its [RestoreFocus] once [ready]) beside a player's, as both are
     * composed while the player is pushed; [onView] names the one focus may enter.
     */
    private fun ComposeUiTest.screens() = setContent {
        Row(Modifier.arrowKeyFocus()) {
            Box(Modifier.focusGate { onView == "grid" }) {
                val memory = rememberFocusMemory()
                Button("Card", modifier = Modifier.rememberFocus(memory, "card"))
                RestoreFocus(memory, ready, fallback = "card")
            }
            Box(Modifier.focusGate { onView == "player" }) {
                Button("Play", modifier = Modifier.focusRequester(play))
            }
        }
    }
}
