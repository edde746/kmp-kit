package dev.edde746.focus

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val LocalOverlays = staticCompositionLocalOf<SnapshotStateList<@Composable () -> Unit>> { error("no overlays") }

/** The kinds of overlay an app draws, each written as the README does, over a screen of two buttons. */
@OptIn(ExperimentalTestApi::class)
class OverlayKindsTest {
    private var dialog by mutableStateOf(false)
    private var sheet by mutableStateOf(false)
    private var menu by mutableStateOf(false)
    private var line by mutableStateOf(false)
    private var page by mutableStateOf(false)
    private var confirm by mutableStateOf(false)
    private var lineTakesFocus by mutableStateOf(false)
    private var entries by mutableStateOf(listOf("Rename", "Delete"))
    private val under = FocusRequester()
    private var keysInSheet = 0
    private lateinit var input: InputModeManager
    private lateinit var host: FocusHost

    @Composable
    private fun ConfirmDialog(onClose: () -> Unit) {
        val cancel = remember { FocusRequester() }
        FocusLayer(modal = true, initialFocus = cancel) {
            Column {
                Button("Confirm", onClose)
                Button("Cancel", onClose, Modifier.focusRequester(cancel))
            }
        }
    }

    @Composable
    private fun Sheet(open: Boolean, content: @Composable () -> Unit) {
        FocusLayer(modal = true, open = open) {
            AnimatedVisibility(open, enter = slideInVertically { it }, exit = slideOutVertically { it }) { content() }
        }
    }

    @Composable
    private fun Menu(open: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
        val layer = rememberFocusLayerState(modal = false, open = open)
        if (!open) return
        Popup(onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
            FocusLayer(layer, Modifier.arrowKeyFocus()) { Column { content() } }
        }
    }

    @Composable
    private fun HostedDialog(content: @Composable () -> Unit) {
        val overlays = LocalOverlays.current
        val layer = rememberFocusLayerState(modal = true)
        val current by rememberUpdatedState(content)
        DisposableEffect(overlays) {
            val overlay: @Composable () -> Unit = { FocusLayer(layer) { current() } }
            overlays += overlay
            onDispose { overlays -= overlay }
        }
    }

    @Composable
    private fun PlayerLine(takesFocus: Boolean) {
        val play = remember { FocusRequester() }
        FocusLayer(modal = false) { Button("Play here", modifier = Modifier.focusRequester(play)) }
        LaunchedEffect(takesFocus) { if (takesFocus) play.requestFocus() }
    }

    @Composable
    private fun Page(content: @Composable () -> Unit) {
        FocusLayer(modal = true, Modifier.fillMaxSize()) { content() }
    }

    @Test
    fun aDialogTakesFocusToItsInitialControlAndGivesItBack() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        dialog = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /** The keys walk the dialog and never leave it, nor does focus asked for in the screen under it. */
    @Test
    fun focusStaysInADialog() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.Tab)
        }
        onNodeWithText("Cancel").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        onNodeWithText("Confirm").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        runOnIdle { assertFalse(under.requestFocus()) }
        onNodeWithText("Confirm").assertIsFocused()
    }

    /** A sheet that slides away gives focus back as it starts to, and takes none on its way; opened again, it does. */
    @Test
    fun aSheetSlidingAwayHasGivenFocusBack() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Rename").assertIsFocused()
        mainClock.autoAdvance = false
        sheet = false
        repeat(3) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Rename").assertExists()
        onNodeWithText("Second").assertIsFocused()
        sheet = true
        repeat(5) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Rename").assertIsFocused()
        sheet = false
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /** With nothing in it to focus yet, a sheet holds focus itself and gets the keys; what comes takes focus. */
    @Test
    fun aSheetStillLoadingHoldsFocus() = runComposeUiTest {
        entries = emptyList()
        app()
        onNodeWithText("Second").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Second").assertDoesNotExist()
        val keys = keysInSheet
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        runOnIdle { assertTrue(keysInSheet > keys, "the key didn't reach the sheet") }
        entries = listOf("Rename")
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Rename").assertIsFocused()
    }

    /** In touch mode a sheet whose focused control left holds focus itself, so the next key goes into it. */
    @Test
    fun aSheetHoldsFocusDroppedInTouchMode() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Delete").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        entries = listOf("Rename")
        waitForIdle()
        onNodeWithText("Rename").assertIsNotFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Rename").assertIsFocused()
    }

    /** A menu in a popup, which has a focus of its own, gives focus back to the button it opened from. */
    @Test
    fun aMenuGivesFocusBackToItsButton() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        menu = true
        waitForIdle()
        onNodeWithText("Rename").requestFocus()
        onNodeWithText("Rename").performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Delete").assertIsFocused()
        runOnIdle { assertTrue(host.isOverlayOpen) }
        menu = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
        runOnIdle { assertFalse(host.isOverlayOpen) }
    }

    /** A line leaves focus alone until the app moves it there, and gives it back to where it was then. */
    @Test
    fun aLineGivesFocusBackToWhereItWasAsItTookIt() = runComposeUiTest {
        app()
        onNodeWithText("First").requestFocus()
        line = true
        waitForIdle()
        onNodeWithText("First").assertIsFocused()
        runOnIdle { assertFalse(host.isOverlayOpen) }
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Second").assertIsFocused()
        lineTakesFocus = true
        waitForIdle()
        onNodeWithText("Play here").assertIsFocused()
        line = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /** A line that never had focus moves none as it goes. */
    @Test
    fun aLineWithoutFocusGivesNoneBack() = runComposeUiTest {
        app()
        onNodeWithText("First").requestFocus()
        line = true
        waitForIdle()
        onNodeWithText("Second").requestFocus()
        line = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /** A line takes focus over a sheet, a dialog over the line; each gives it back to the one under it. */
    @Test
    fun aDialogOverALineOverASheetEachGiveFocusBack() = runComposeUiTest {
        app()
        onNodeWithText("First").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Delete").requestFocus()
        line = true
        lineTakesFocus = true
        waitForIdle()
        onNodeWithText("Play here").assertIsFocused()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        dialog = false
        waitForIdle()
        onNodeWithText("Play here").assertIsFocused()
        line = false
        waitForIdle()
        onNodeWithText("Delete").assertIsFocused()
    }

    /** A page over the whole app, drawn in the content itself. */
    @Test
    fun aPageInTheContentKeepsFocusAndGivesItBack() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        page = true
        waitForIdle()
        onNodeWithText("Save").assertIsFocused()
        onRoot().performKeyInput {
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionDown)
        }
        onNodeWithText("Save").assertIsFocused()
        page = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /** A confirmation over a sheet hides the sheet from a screen reader, as the sheet hides the content. */
    @Test
    fun aScreenReaderReachesOnlyTheTopModalOverlay() = runComposeUiTest {
        app()
        sheet = true
        waitForIdle()
        onNodeWithText("First").assertDoesNotExist()
        onNodeWithText("Rename").assertExists()
        confirm = true
        waitForIdle()
        onNodeWithText("Rename").assertDoesNotExist()
        onNodeWithText("Cancel").assertExists()
        confirm = false
        waitForIdle()
        onNodeWithText("Rename").assertExists()
    }

    /** The confirmed action removes the entry it was asked from: focus goes back into the sheet, not to nothing. */
    @Test
    fun aConfirmationWhoseOpenerLeftGivesFocusBackToTheSheet() = runComposeUiTest {
        app()
        onNodeWithText("First").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Delete").requestFocus()
        confirm = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        entries = listOf("Rename")
        confirm = false
        waitForIdle()
        onNodeWithText("Rename").assertIsFocused()
    }

    /** A confirmation closing together with the sheet it was asked from: focus goes to the sheet's opener. */
    @Test
    fun aConfirmationClosingWithItsSheetGivesFocusBackToTheSheetsOpener() = runComposeUiTest {
        app()
        onNodeWithText("Second").requestFocus()
        sheet = true
        waitForIdle()
        onNodeWithText("Delete").requestFocus()
        confirm = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        confirm = false
        sheet = false
        waitForIdle()
        onNodeWithText("Second").assertIsFocused()
    }

    /**
     * A dialog drawn in the overlays, asked for in a screen that disables its opener in the same pass (a Connect while it
     * connects): it gives focus back to the opener, enabled again.
     */
    @Test
    fun aHostedDialogGivesFocusBackToTheOpenerDisabledAsItOpened() = runComposeUiTest {
        val overlays = mutableStateListOf<@Composable () -> Unit>()
        setContent {
            FocusHostBox(overlays = { for (overlay in overlays) key(overlay) { overlay() } }) {
                CompositionLocalProvider(LocalOverlays provides overlays) {
                    Column {
                        Button("First")
                        BasicText("Connect", Modifier.overlayOpener().clickable(enabled = !dialog) { dialog = true })
                        if (dialog) HostedDialog { Button("Cancel") }
                    }
                }
            }
        }
        onNodeWithText("Connect").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        dialog = false
        waitForIdle()
        onNodeWithText("Connect").assertIsFocused()
    }

    private fun ComposeUiTest.app() = setContent {
        input = LocalInputModeManager.current
        val visibility = remember { FocusVisibility(false) }
        FocusHostBox(
            Modifier.size(600.dp).trackFocusVisibility(visibility, tv = false).arrowKeyFocus(),
            overlays = {
                Column(
                    Modifier.onKeyEvent {
                        keysInSheet++
                        false
                    },
                ) {
                    Sheet(sheet) { Column { for (entry in entries) Button(entry) } }
                }
                if (confirm) ConfirmDialog { confirm = false }
                if (line) PlayerLine(lineTakesFocus)
                if (dialog) ConfirmDialog { dialog = false }
            },
        ) {
            host = LocalFocusHost.current!!
            Column {
                Button("First", modifier = Modifier.focusRequester(under))
                Button("Second")
                Menu(menu, onDismiss = { menu = false }) { for (entry in entries) Button(entry) }
                if (page) Page { Button("Save") }
            }
        }
    }
}
