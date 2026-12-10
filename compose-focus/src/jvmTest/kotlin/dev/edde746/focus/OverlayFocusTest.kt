package dev.edde746.focus

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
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

    /** A dialog's scrim keeps a screen reader from what lies under it: the host's covered state hides the content. */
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
