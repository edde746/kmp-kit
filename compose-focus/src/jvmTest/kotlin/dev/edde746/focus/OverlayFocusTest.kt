package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test

/**
 * An overlay that closes gives focus back to the control that opened it ([overlayOpener]), or, once that control is
 * gone, to the control nearest its place on its screen, its own row first: never to the navigation, which the platform
 * hands focus to when the focused control leaves. A screen of two services, each with a row of its own, is the screen.
 */
@OptIn(ExperimentalTestApi::class)
class OverlayFocusTest {
    private var dialog by mutableStateOf(false)
    private var connected by mutableStateOf(setOf("First"))
    private var notice by mutableStateOf(false)
    private var navigationOpens by mutableStateOf(false)

    @Test
    fun aClosedDialogGivesFocusBackToItsOpener() = runComposeUiTest {
        screen()
        onNodeWithText("Connect Second").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        dialog = false
        waitForIdle()
        onNodeWithText("Connect Second").assertIsFocused()
    }

    /**
     * By touch a dialog opened with nothing focused leaves no element focused as it closes, over a screen or over
     * another dialog: a text field would raise the keyboard. So does one opened from a field.
     */
    @Test
    fun onATouchScreenAClosedDialogFocusesNoField() = runComposeUiTest {
        closeByTouch(desktop = false)
        onNodeWithTag("search").assertIsNotFocused()
    }

    /** On the desktop, where a click begins touch mode, a field that had focus gets it back, no other. */
    @Test
    fun afterAClickAClosedDialogFocusesOnlyTheFieldItWasOpenedFrom() = runComposeUiTest {
        closeByTouch(desktop = true)
        onNodeWithTag("search").assertIsFocused()
    }

    /** Dialogs closed in touch mode over nothing focused, then one over the focused field "search". */
    private fun ComposeUiTest.closeByTouch(desktop: Boolean) {
        var editor by mutableStateOf(false)
        lateinit var input: InputModeManager
        setContent {
            input = LocalInputModeManager.current
            CompositionLocalProvider(LocalDesktopApp provides desktop) {
                FocusHostBox(
                    Modifier.size(600.dp, 400.dp),
                    overlays = {
                        if (editor) TestDialog { BasicTextField(rememberTextFieldState(), Modifier.size(200.dp, 40.dp).testTag("name")) }
                        if (dialog) TestDialog { Button("Cancel") }
                    },
                ) {
                    val screen = remember { ScreenFocus { true } }
                    Column(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                        BasicTextField(rememberTextFieldState(), Modifier.size(200.dp, 40.dp).overlayOpener().testTag("search"))
                        Button("Card")
                    }
                }
            }
        }
        runOnIdle { input.requestInputMode(InputMode.Touch) }
        onAllNodes(isFocused()).assertCountEquals(0)
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithTag("search").assertIsNotFocused()

        editor = true
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithTag("name").assertIsNotFocused()
        editor = false
        waitForIdle()
        onNodeWithTag("search").assertIsNotFocused()

        onNodeWithTag("search").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertExists()
        dialog = false
        waitForIdle()
    }

    /**
     * The dialog closes as its opener turns into another control, and a notice arriving at the top of the screen pushes
     * the rows down by a row: focus goes to the control in the opener's row, not to the one now at the opener's place.
     */
    @Test
    fun anOpenerReplacedAsTheDialogClosesGivesFocusToTheControlInItsRow() = runComposeUiTest {
        screen()
        onNodeWithText("Connect Second").requestFocus()
        dialog = true
        waitForIdle()
        dialog = false
        connected = setOf("First", "Second")
        notice = true
        waitForIdle()
        onNodeWithText("Disconnect Second").assertIsFocused()
    }

    /**
     * The dialog closes, focus goes back to its opener, and the opener turns into another control once a server answers:
     * focus goes to that control, not to the screen's first control.
     */
    @Test
    fun anOpenerReplacedAfterTheDialogClosedGivesFocusToTheControlInItsPlace() = runComposeUiTest {
        connected = setOf("First", "Second")
        screen()
        onNodeWithText("Disconnect Second").requestFocus()
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Disconnect Second").assertIsFocused()
        connected = setOf("First")
        waitForIdle()
        onNodeWithText("Connect Second").assertIsFocused()
    }

    /**
     * An element of the screen's focus memory gone under the dialog it opened: focus goes to the one now in its place,
     * the last one's to the one before it, not to the screen's fallback.
     */
    @Test
    fun anOpenerOfTheScreensMemoryGoneGivesFocusToTheElementInItsPlaceNotToTheFallback() = runComposeUiTest {
        var cards by mutableStateOf(listOf("A", "B", "C", "D"))
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Cancel", { dialog = false }) }) {
                val screen = remember { ScreenFocus { true } }
                Box(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        val memory = rememberFocusMemory()
                        LazyRow { items(cards, key = { it }) { Button(it, modifier = Modifier.rememberFocus(memory, it)) } }
                        RestoreFocus(memory, ready = true, fallback = cards.first())
                    }
                }
            }
        }
        for ((opener, taker) in listOf("B" to "C", "D" to "C")) {
            onNodeWithText(opener).requestFocus()
            dialog = true
            waitForIdle()
            cards = cards - opener
            waitForIdle()
            dialog = false
            waitForIdle()
            onNodeWithText(taker).assertIsFocused()
        }
    }

    /**
     * A page drawn in the screen's content, whose button opens a dialog and goes: focus stays in the page, not on the
     * screen's button under it, which is nearer.
     */
    @Test
    fun anOpenerGoneFromAPageInTheContentLeavesFocusInThePage() = runComposeUiTest {
        var deleted by mutableStateOf(false)
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Cancel") }) {
                val screen = remember { ScreenFocus { true } }
                Box(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        Button("Under", modifier = Modifier.offset(y = 200.dp))
                        FocusLayer(modal = true, Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize()) {
                                Button("Save")
                                if (!deleted) Button("Delete", modifier = Modifier.offset(y = 200.dp))
                            }
                        }
                    }
                }
            }
        }
        onNodeWithText("Delete").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Cancel").assertIsFocused()
        deleted = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Save").assertIsFocused()
    }

    /** A sidebar in the screen, no opener, nearer to the card that went than the row's other card is. */
    @Test
    fun anOpenerGoneBesideASidebarGivesFocusToTheRowsOtherCard() = runComposeUiTest {
        var cards by mutableStateOf(listOf("A", "B"))
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Cancel") }) {
                val screen = remember { ScreenFocus { true } }
                Box(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Sidebar") }
                        for (card in cards) key(card) { Button(card, modifier = Modifier.offset(x = if (card == "A") 80.dp else 400.dp)) }
                    }
                }
            }
        }
        onNodeWithText("A").requestFocus()
        dialog = true
        waitForIdle()
        cards = listOf("B")
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("B").assertIsFocused()
    }

    /** Turned off as openers while one of them has focus: the overlay gives focus to the screen, not back to it. */
    @Test
    fun aFocusedControlThatIsNoOpenerAnyMoreGetsNoFocusBack() = runComposeUiTest {
        navigationOpens = true
        screen()
        onNodeWithText("Navigation").requestFocus()
        navigationOpens = false
        waitForIdle()
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Disconnect First").assertIsFocused()
    }

    /** A control that becomes an opener while it has focus is one at once. */
    @Test
    fun aFocusedControlThatBecomesAnOpenerGetsFocusBack() = runComposeUiTest {
        screen()
        onNodeWithText("Navigation").requestFocus()
        navigationOpens = true
        waitForIdle()
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Navigation").assertIsFocused()
    }

    /** A chip keyed by its value, whose menu picks another: focus goes back to the chip, not to the fallback. */
    @Test
    fun anOpenerWhoseKeyFollowsTheValuePickedGetsFocusBack() = runComposeUiTest {
        var sort by mutableStateOf("Title")
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Year") }) {
                val screen = remember { ScreenFocus { !dialog } }
                Box(screen.modifier.focusGate(screen.onView)) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        val memory = rememberFocusMemory()
                        Column {
                            Button("Shuffle", modifier = Modifier.rememberFocus(memory, "shuffle"))
                            Button("Sort: $sort", modifier = Modifier.rememberFocus(memory, "sort:$sort"))
                        }
                        RestoreFocus(memory, ready = true, fallback = "shuffle")
                    }
                }
            }
        }
        onNodeWithText("Sort: Title").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Year").assertIsFocused()
        sort = "Year"
        dialog = false
        waitForIdle()
        onNodeWithText("Sort: Year").assertIsFocused()
    }

    /**
     * Another screen takes the place of the one a dialog opened over, on the same node: with no opener, focus goes to the
     * screen now there, not to the navigation.
     */
    @Test
    fun aScreenSwappedInPlaceUnderADialogTakesFocusAsItCloses() = runComposeUiTest {
        var route by mutableStateOf("A")
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Cancel") }) {
                Row {
                    CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Navigation") }
                    val screen = remember(route) { ScreenFocus { true } }
                    Box(screen.modifier.focusGate(screen.onView)) {
                        CompositionLocalProvider(LocalScreenFocus provides screen) { key(route) { Button("Card $route") } }
                    }
                }
            }
        }
        onNodeWithText("Navigation").requestFocus()
        dialog = true
        waitForIdle()
        route = "B"
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Card B").assertIsFocused()
    }

    /** A dialog's scrim keeps a screen reader from what lies under it: the open layer hides the content. */
    @Test
    fun whileADialogCoversTheContentAScreenReaderReachesOnlyTheDialog() = runComposeUiTest {
        screen()
        onNodeWithText("Connect Second").requestFocus()
        dialog = true
        waitForIdle()
        onNodeWithText("Connect Second").assertDoesNotExist()
        onNodeWithText("Cancel").assertExists()
        dialog = false
        waitForIdle()
        onNodeWithText("Connect Second").assertExists()
    }

    /** A control that becomes an opener while it is on screen (its part of the app turned into a screen's) is one. */
    @Test
    fun aControlThatBecomesAnOpenerWhileAttachedGetsFocusBack() = runComposeUiTest {
        screen()
        waitForIdle()
        navigationOpens = true
        waitForIdle()
        onNodeWithText("Navigation").requestFocus()
        dialog = true
        waitForIdle()
        dialog = false
        waitForIdle()
        onNodeWithText("Navigation").assertIsFocused()
    }

    /**
     * Focus walked to the navigation from a screen's row, and the screen changed meanwhile (another one pushed): given
     * back to the row, which is gone with its screen, it goes into the screen on view, which keeps no focus memory.
     */
    @Test
    fun focusGivenBackToAnOpenerGoneWithItsScreenEntersTheScreenOnView() = runComposeUiTest {
        var top by mutableStateOf("Video Playback")
        var opener: FocusPlace? = null
        setContent {
            TestApp(Modifier.size(600.dp, 400.dp)) {
                val host = LocalFocusHost.current
                Row {
                    CompositionLocalProvider(LocalOverlayOpeners provides false) {
                        // As an app's navigation gives Right back to the element focus left the screen from.
                        Button("Navigation", modifier = Modifier.onPreviewKeyEvent { event ->
                            val back = opener
                            if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionRight || back == null) return@onPreviewKeyEvent false
                            opener = null
                            back.returnFocus()
                            true
                        })
                    }
                    Box(Modifier.fillMaxSize().focusProperties { onExit = { opener = host?.focusedPlace() } }.focusGroup()) {
                        key(top) {
                            val screen = remember { ScreenFocus { true } }
                            Box(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                                CompositionLocalProvider(LocalScreenFocus provides screen) {
                                    if (top == "Video Playback") {
                                        val memory = rememberFocusMemory()
                                        Button("mpv.conf", modifier = Modifier.rememberFocus(memory, "mpv.conf"))
                                        RestoreFocus(memory, ready = true, fallback = "mpv.conf")
                                    } else {
                                        Column {
                                            Button("Line")
                                            Button("Add line")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        onNodeWithText("mpv.conf").requestFocus()
        waitForIdle()
        onNodeWithText("Navigation").requestFocus()
        waitForIdle()
        top = "mpv.conf page"
        waitForIdle()
        onNodeWithText("Navigation").assertIsFocused()

        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        onNodeWithText("Line").assertIsFocused()
    }

    /**
     * The navigation (no overlay gives focus back to it), then a screen: a notice while [notice], and a row per service,
     * its Connect or Disconnect by [connected]; a dialog over them while [dialog].
     */
    private fun ComposeUiTest.screen() = setContent {
        TestApp(Modifier.size(600.dp, 400.dp), dialog = dialog, dialogContent = { Button("Cancel", { dialog = false }) }) {
            Row {
                CompositionLocalProvider(LocalOverlayOpeners provides navigationOpens) { Button("Navigation") }
                val screen = remember { ScreenFocus { true } }
                Box(Modifier.fillMaxSize().then(screen.modifier).focusGate { true }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        LazyColumn {
                            if (notice) item(key = "notice") { BasicText("Second is connected.", Modifier.size(300.dp, 40.dp)) }
                            for (service in listOf("First", "Second")) {
                                item(key = service) {
                                    Row(Modifier.size(300.dp, 40.dp)) {
                                        BasicText(service, Modifier.size(100.dp, 40.dp))
                                        if (service in connected) Button("Disconnect $service") else Button("Connect $service")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
