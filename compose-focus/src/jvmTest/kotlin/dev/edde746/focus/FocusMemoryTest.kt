package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A screen's [FocusMemory] gives focus back to the element it remembers while that element may take it, and to its
 * fallback otherwise; it tells focus the screen placed from focus the user moved; and the screen points at its elements
 * by key ([focusEntry]) or by a requester of its own ([rememberFocus]).
 */
@OptIn(ExperimentalTestApi::class)
class FocusMemoryTest {
    private var onView by mutableStateOf(true)
    private var rows by mutableStateOf(listOf("One", "Two", "Three"))
    private var remembered by mutableStateOf<(String) -> Boolean>({ true })
    private lateinit var memory: FocusMemory

    /** A server removed while its row was the one remembered: coming back, focus goes to the fallback, not the row. */
    @Test
    fun aRememberedElementThatMayNotTakeFocusGivesWayToTheFallback() = runComposeUiTest {
        screen()
        onNodeWithText("Two").requestFocus()
        onView = false
        onNodeWithText("Navigation").requestFocus()
        waitForIdle()
        remembered = { it != "Two" }
        onView = true
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
    }

    @Test
    fun aRememberedElementThatMayTakeFocusGetsItBack() = runComposeUiTest {
        screen()
        onNodeWithText("Two").requestFocus()
        onView = false
        onNodeWithText("Navigation").requestFocus()
        waitForIdle()
        onView = true
        waitForIdle()
        onNodeWithText("Two").assertIsFocused()
    }

    /** Focus the screen gave its fallback is placed, the screen's to move; once the user moves it, it isn't. */
    @Test
    fun focusOnTheFallbackIsPlacedUntilTheUserMovesIt() = runComposeUiTest {
        screen()
        waitForIdle()
        onNodeWithText("One").assertIsFocused()
        runOnIdle { assertTrue(memory.focusPlaced) }
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Two").assertIsFocused()
        runOnIdle { assertFalse(memory.focusPlaced) }
    }

    /** A modifier built and never attached (a discarded modifier, an abandoned composition) leaves no key held. */
    @Test
    fun aNeverAttachedElementLeavesNoKey() = runComposeUiTest {
        val memory = FocusMemory(null)
        var shown by mutableStateOf(true)
        setContent {
            Modifier.rememberFocus(memory, "Discarded")
            if (shown) Box(Modifier.rememberFocus(memory, "Shown").focusTarget())
        }
        runOnIdle {
            assertFalse(memory.holds("Discarded"))
            assertTrue(memory.holds("Shown"))
        }
        shown = false
        runOnIdle { assertFalse(memory.holds("Shown")) }
    }

    private fun ComposeUiTest.twoElements(memory: FocusMemory, second: () -> Boolean = { true }) = setContent {
        Column {
            Box(Modifier.rememberFocus(memory, "A").focusTarget())
            if (second()) Box(Modifier.rememberFocus(memory, "B").focusTarget())
        }
    }

    /** A placement holds per frame, gives way to the user moving focus, and never comes from a key with no element. */
    @Test
    fun placeIsIdempotentAndFailsForAKeyWithNoElement() = runComposeUiTest {
        val memory = FocusMemory(null)
        var shown by mutableStateOf(true)
        twoElements(memory) { shown }
        runOnIdle {
            assertFalse(memory.place("Missing"))
            assertFalse(memory.focusPlaced)
            assertTrue(memory.place("A"))
            assertTrue(memory.place("A"))
        }
        runOnIdle {
            assertTrue(memory.focusPlaced)
            assertTrue(memory.focus("B"))
        }
        runOnIdle { assertFalse(memory.focusPlaced) }
        // B was focused last, so the memory keeps its key; with its element gone it can't be placed.
        shown = false
        runOnIdle {
            assertFalse(memory.place("B"))
            assertFalse(memory.focusPlaced)
        }
    }

    /** Ending a placement keeps focus where it is; ending none does nothing. */
    @Test
    fun endPlacementKeepsFocusAndIsIdempotent() = runComposeUiTest {
        val memory = FocusMemory(null)
        twoElements(memory)
        runOnIdle { memory.endPlacement() }
        runOnIdle { assertTrue(memory.place("B")) }
        runOnIdle {
            memory.endPlacement()
            memory.endPlacement()
            assertFalse(memory.focusPlaced)
            assertTrue(memory.focusedKey == "B")
        }
    }

    /** A pane whose content is still loading: focus goes into it once it is ready, not before. */
    @Test
    fun focusIntoWaitsUntilTheContentIsReady() = runComposeUiTest {
        var ready by mutableStateOf(false)
        val pane = FocusRequester()
        setContent {
            Column {
                Button("Navigation")
                Column(Modifier.focusRequester(pane).focusGroup()) { Button("Row") }
                FocusInto(pane, key = Unit, ready = ready)
            }
        }
        waitForIdle()
        onNodeWithText("Row").assertIsNotFocused()
        ready = true
        waitForIdle()
        onNodeWithText("Row").assertIsFocused()
    }

    /** An arrow into a group lands on the memory's element the group names, whatever lies nearest the move. */
    @Test
    fun anArrowEntersAGroupOnTheElementItsMemoryKeyNames() = runComposeUiTest {
        setContent {
            Row(Modifier.arrowKeyFocus()) {
                Button("Outside")
                memory = rememberFocusMemory()
                Column(Modifier.focusEntry(memory, "c")) {
                    for (row in listOf("a", "b", "c")) Button(row, modifier = Modifier.rememberFocus(memory, row))
                }
            }
        }
        onNodeWithText("Outside").requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithText("c").assertIsFocused()
    }

    /** An element under the screen's own requester is part of the memory: focus by key, or by the requester. */
    @Test
    fun anElementWithItsOwnRequesterIsFocusedByKeyAndByRequester() = runComposeUiTest {
        val play = FocusRequester()
        setContent {
            Column {
                memory = rememberFocusMemory()
                Button("Play", modifier = Modifier.rememberFocus(memory, "play", play))
                Button("Other", modifier = Modifier.rememberFocus(memory, "other"))
            }
        }
        runOnIdle { assertTrue(memory.focus("play")) }
        onNodeWithText("Play").assertIsFocused()
        runOnIdle { assertTrue(memory.focus("other")) }
        runOnIdle { play.requestFocus() }
        onNodeWithText("Play").assertIsFocused()
        runOnIdle { assertTrue(memory.lastFocused == "play") }
    }

    /** The navigation, then a screen of [rows] in a focus memory, its first the fallback, on view while [onView]. */
    private fun ComposeUiTest.screen() = setContent {
        TestApp {
            Column(Modifier.arrowKeyFocus()) {
                CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Navigation") }
                val screen = remember { ScreenFocus { onView } }
                Box(screen.modifier.focusGate { onView }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        memory = rememberFocusMemory()
                        Column {
                            for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row)) }
                        }
                        RestoreFocus(memory, ready = true, fallback = rows.firstOrNull(), remembered = remembered)
                    }
                }
            }
        }
    }
}
