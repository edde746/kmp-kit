package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A screen ([ScreenFocus]) and a dialog never sit on view with nothing focused: the focused row leaving sends focus
 * back into the screen, a dialog that closes gives focus back to the row that opened it, and a screen coming on view
 * without focus in it takes it.
 */
@OptIn(ExperimentalTestApi::class)
class FocusHomeTest {
    private var rows by mutableStateOf(listOf("One", "Two", "Three"))
    private var dialog by mutableStateOf(false)
    private var onView by mutableStateOf(true)

    /**
     * A screen opened under a sheet and never focused: when the sheet closes, focus goes from wherever it was (the
     * navigation) to the screen's fallback.
     */
    @Test
    fun aScreenComingOnViewWithoutFocusTakesItAtItsFallback() = runComposeUiTest {
        onView = false
        screen()
        onNodeWithText("Navigation").requestFocus()
        waitForIdle()
        onView = true
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
    }

    /** A row removed while focused (an item deleted from its menu): focus goes to the screen's first row. */
    @Test
    fun theFocusedRowLeavingSendsFocusToTheScreensFallback() = runComposeUiTest {
        screen()
        onNodeWithText("Three").requestFocus()
        rows = listOf("One", "Two")
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
    }

    /**
     * The focused row leaves with nothing to take its place for longer than the screen waits (its content reloading):
     * the screen holds focus meanwhile, and a D-pad key then takes it to what has come, where it would do nothing.
     */
    @Test
    fun aKeyTakesFocusToTheScreensHomeThatCameAfterItStoppedWaiting() = runComposeUiTest {
        screen()
        onNodeWithText("Three").requestFocus()
        rows = emptyList()
        waitForIdle()
        rows = listOf("Four")
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithText("Four").assertIsFocused()
    }

    /** A pane that is a surface of its own leaves whole, focus in it: the screen around it takes the drop. */
    @Test
    fun aFocusedPaneLeavingWholeSendsFocusToTheScreensFallback() = runComposeUiTest {
        var pane by mutableStateOf(true)
        var controls by mutableStateOf(true)
        setContent {
            TestApp {
                val screen = remember { ScreenFocus { true } }
                Column {
                    Button("Navigation")
                    Box(screen.modifier.focusGate { true }) {
                        CompositionLocalProvider(LocalScreenFocus provides screen) {
                            val memory = rememberFocusMemory()
                            Column {
                                if (pane) {
                                    val home = remember { FocusRequester() }
                                    Box(Modifier.focusHomeGroup { home.requestFocus() }.focusRequester(home).focusGroup()) {
                                        if (controls) Button("Pane")
                                    }
                                }
                                Button("One", modifier = Modifier.rememberFocus(memory, "One"))
                            }
                            RestoreFocus(memory, ready = true, fallback = "One")
                        }
                    }
                }
            }
        }
        onNodeWithText("Pane").requestFocus()
        waitForIdle()
        pane = false
        waitForIdle()
        onNodeWithText("One").assertIsFocused()

        // The same while the pane holds focus itself, with nothing in it to take it.
        pane = true
        waitForIdle()
        onNodeWithText("Pane").requestFocus()
        controls = false
        waitForIdle()
        onNodeWithText("One").assertIsNotFocused()
        pane = false
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
    }

    /** A confirmation answered: focus goes back to the row that asked, not nowhere. */
    @Test
    fun aClosingDialogGivesFocusBackToTheRowThatOpenedIt() = runComposeUiTest {
        screen()
        onNodeWithText("Two").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Yes").assertIsFocused()
        dialog = false
        waitForIdle()
        onNodeWithText("Two").assertIsFocused()
    }

    /**
     * A hand-off that never ends (one a surface left registered) holds the screen back only for a while: the focused row
     * leaving still sends focus to the screen's fallback.
     */
    @Test
    fun aHandOffThatNeverEndsDelaysTheScreenOnlyForAWhile() = runComposeUiTest {
        setContent {
            TestApp {
                val host = LocalFocusHost.current
                SideEffect { host?.startHandOff(Unit) }
                val screen = remember { ScreenFocus { true } }
                Box(screen.modifier) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        val memory = rememberFocusMemory()
                        Column {
                            for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row)) }
                        }
                        RestoreFocus(memory, ready = true, fallback = rows.firstOrNull())
                    }
                }
            }
        }
        onNodeWithText("Three").requestFocus()
        rows = listOf("One", "Two")
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
    }

    /**
     * A focused card that leaves its shelf hands focus to the card taking its place, however many frames that card
     * takes to compose its button: the screen around the shelf waits for the hand-off ([FocusHost.startHandOff]), and
     * never takes focus to its fallback meanwhile.
     */
    @Test
    fun aShelfHandingFocusToALateCardKeepsTheScreenFromTakingIt() = runComposeUiTest {
        var cards by mutableStateOf(listOf("A"))
        var fallbackFocused = 0
        val shelf = Any()
        val row = FocusRequester()
        setContent {
            TestApp {
                val host = LocalFocusHost.current
                val screen = remember { ScreenFocus { true } }
                Box(screen.modifier) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        val memory = rememberFocusMemory()
                        Column {
                            Button("Top", modifier = Modifier.rememberFocus(memory, "top").onFocusChanged { if (it.hasFocus) fallbackFocused++ })
                            // The shelf: its cards changed, it hands focus to its first card.
                            var pending by remember { mutableStateOf<List<String>?>(null) }
                            val shown = remember { arrayOf(cards) }
                            SideEffect {
                                if (shown[0] == cards) return@SideEffect
                                shown[0] = cards
                                host?.startHandOff(shelf)
                                pending = cards
                            }
                            Row(Modifier.focusRequester(row).focusGroup()) {
                                for (card in cards) key(card) { LateButton(card, late = card != "A") }
                            }
                            pending?.let { handing ->
                                LaunchedEffect(handing) {
                                    for (frame in 0 until 30) {
                                        withFrameNanos { }
                                        if (row.requestFocus()) break
                                    }
                                    host?.endHandOff(shelf)
                                    pending = null
                                }
                            }
                        }
                        RestoreFocus(memory, ready = true, fallback = "top")
                    }
                }
            }
        }
        onNodeWithText("A").requestFocus()
        waitForIdle()
        fallbackFocused = 0
        cards = listOf("B")
        waitForIdle()
        onNodeWithText("B").assertIsFocused()
        assertEquals(0, fallbackFocused, "the screen took focus to its fallback while the shelf handed it on")
    }

    /** A card whose button comes a few frames after the card, where [late]. */
    @Composable
    private fun LateButton(label: String, late: Boolean) {
        var shown by remember { mutableStateOf(!late) }
        LaunchedEffect(Unit) {
            repeat(3) { withFrameNanos { } }
            shown = true
        }
        if (shown) Button(label)
    }

    /**
     * A screen composed again (popped back to) remembers its row from before; focus that drops in it before anything of
     * it took focus (a loading row that had it going) goes to that row, not to the screen's first.
     */
    @Test
    fun aScreenComposedAgainSendsFocusDroppedInItToItsRememberedRow() = runComposeUiTest {
        var shown by mutableStateOf(true)
        var loading by mutableStateOf(false)
        setContent {
            TestApp {
                val saved = rememberSaveableStateHolder()
                if (shown) {
                    saved.SaveableStateProvider("screen") {
                        val screen = remember { ScreenFocus { true } }
                        Box(screen.modifier) {
                            CompositionLocalProvider(LocalScreenFocus provides screen) {
                                val memory = rememberFocusMemory()
                                Column {
                                    if (loading) Button("Loading")
                                    for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row)) }
                                }
                                RestoreFocus(memory, ready = false, fallback = rows.first())
                            }
                        }
                    }
                }
            }
        }
        onNodeWithText("Two").requestFocus()
        waitForIdle()
        shown = false
        waitForIdle()
        loading = true
        shown = true
        waitForIdle()
        onNodeWithText("Loading").requestFocus()
        waitForIdle()

        loading = false
        waitForIdle()
        onNodeWithText("Two").assertIsFocused()
    }

    /**
     * A screen pushed over the focused one (a result opened with the remote) takes focus as it comes on view, holding it
     * while its content loads: the covered screen's element leaving never drops focus (on Android to the navigation),
     * and a key pressed meanwhile never lands on the covered screen. Its content, once there, gets focus.
     */
    @Test
    fun aScreenPushedOverTheFocusedOneHoldsFocusWhileItLoads() = runComposeUiTest {
        var top by mutableStateOf("A")
        var covered by mutableStateOf(true)
        var loaded by mutableStateOf(false)
        setContent {
            TestApp {
                Column {
                    CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Navigation") }
                    Box {
                        if (covered) Page(listOf("A1", "A2"), onView = { top == "A" }, ready = true)
                        if (top == "B") Page(if (loaded) listOf("B1") else emptyList(), onView = { top == "B" }, ready = loaded)
                    }
                }
            }
        }
        onNodeWithText("A1").requestFocus()
        waitForIdle()

        top = "B"
        waitForIdle()
        onNodeWithText("A1").assertIsNotFocused()
        covered = false
        waitForIdle()
        onNodeWithText("Navigation").assertIsNotFocused()
        loaded = true
        waitForIdle()
        onNodeWithText("B1").assertIsFocused()
    }

    /**
     * On the desktop a screen the mouse left comes back with nothing focused (touch mode), and Compose moves focus with
     * Tab only: the screen holds focus itself, so the first arrow key takes it to the remembered element.
     */
    @Test
    fun anArrowAfterComingBackByMouseFocusesTheRememberedElement() = runComposeUiTest {
        comeBackByMouse(android = false)
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        onNodeWithTag("field").assertIsFocused()
    }

    /** On Android the platform finds the first key's focus itself: the screen holds none, and the key reaches nothing. */
    @Test
    fun onAndroidAScreenComingBackByTouchHoldsNoFocus() = runComposeUiTest {
        comeBackByMouse(android = true)
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        onNodeWithTag("field").assertIsNotFocused()
    }

    /** A search field clicked, its result opened by a click, and Back clicked there: the search again, nothing focused. */
    private fun ComposeUiTest.comeBackByMouse(android: Boolean) {
        var onView by mutableStateOf("search")
        setContent {
            val saved = rememberSaveableStateHolder()
            Box(Modifier.size(400.dp).arrowKeyFocus()) {
                TestApp(android = android) {
                    if (onView == "search") {
                        saved.SaveableStateProvider("search") {
                            val screen = remember { ScreenFocus { true } }
                            Box(Modifier.fillMaxSize().then(screen.modifier)) {
                                CompositionLocalProvider(LocalScreenFocus provides screen) {
                                    val memory = rememberFocusMemory()
                                    Column {
                                        BasicTextField(rememberTextFieldState(), Modifier.size(200.dp, 40.dp).rememberFocus(memory, "field").testTag("field"))
                                        Button("Result", { onView = "detail" })
                                    }
                                    RestoreFocus(memory, ready = true, fallback = "field")
                                }
                            }
                        }
                    } else {
                        Button("Back", { onView = "search" })
                    }
                }
            }
        }
        onNodeWithTag("field").performMouseInput { click() }
        onNodeWithTag("field").assertIsFocused()
        onNodeWithText("Result").performMouseInput { click() }
        onNodeWithText("Back").performMouseInput { click() }
        waitForIdle()
        onNodeWithTag("field").assertIsNotFocused()
    }

    /** A screen of [rows] in its focus memory, the first its fallback, on view while [onView]. */
    @Composable
    private fun Page(rows: List<String>, onView: () -> Boolean, ready: Boolean) {
        val screen = remember { ScreenFocus(onView) }
        Box(screen.modifier.focusGate(onView)) {
            CompositionLocalProvider(LocalScreenFocus provides screen) {
                val memory = rememberFocusMemory()
                Column {
                    for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row)) }
                }
                RestoreFocus(memory, ready = ready, fallback = rows.firstOrNull())
            }
        }
    }

    /**
     * The navigation (no overlay gives focus back to it), then a screen of [rows] in a focus memory (the first its
     * fallback), and a dialog while [dialog].
     */
    private fun ComposeUiTest.screen() = setContent {
        TestApp(dialog = dialog, dialogContent = { Button("Yes", { dialog = false }) }) {
            val screen = remember { ScreenFocus { onView } }
            Column {
                CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Navigation") }
                Box(screen.modifier.focusGate { onView }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        val memory = rememberFocusMemory()
                        Column {
                            for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row)) }
                        }
                        RestoreFocus(memory, ready = true, fallback = rows.firstOrNull())
                    }
                }
            }
        }
    }
}
