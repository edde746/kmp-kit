package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private var dialog by mutableStateOf(false)
    private var lower by mutableStateOf(false)
    private var upper by mutableStateOf(false)
    private var upperRows by mutableStateOf(emptyList<String>())
    private var notice by mutableStateOf(false)
    private var line by mutableStateOf(false)
    private var lineTakesFocus = true
    private var sheetModal by mutableStateOf(true)
    private var generation by mutableStateOf(0)
    private val lineFocus = FocusRequester()
    private val refreshFocus = FocusRequester()
    private lateinit var memory: FocusMemory
    private lateinit var input: InputModeManager
    private val navigation = FocusRequester()
    private var visibility by mutableStateOf(FocusVisibility(false))

    /**
     * A screen that came on view in touch mode, where its elements can't take focus: the key that ends the touch (on
     * Android it leaves touch mode and puts focus on the window's first element, the navigation) brings focus to the
     * screen's fallback.
     */
    @Test
    fun leavingTouchModeWithNothingOfTheScreenFocusedBringsItsFocus() = runComposeUiTest {
        onView = false
        screen(androidTouch = true)
        touch()
        onView = true
        waitForIdle()
        onNodeWithText("One").assertIsNotFocused()
        androidKeyAfterTouch()
        onNodeWithText("One").assertIsFocused()
    }

    /** A key the user presses after the one that ended a touch, while the fallback is on its way, keeps focus its own. */
    @Test
    fun aKeyAfterTheOneThatEndedATouchKeepsFocusWhereItWent() = runComposeUiTest {
        rows = emptyList()
        onView = false
        mainClock.autoAdvance = false
        screen(androidTouch = true)
        frames(2)
        touch()
        onView = true
        frames(2)
        androidKeyAfterTouch()
        frames(2)
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Settings").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Settings").assertIsFocused()
    }

    /** The element that had focus before a touch took it (as Android's touch mode does) has it again after. */
    @Test
    fun leavingTouchModeGivesFocusBackToTheElementItHadBefore() = runComposeUiTest {
        screen(androidTouch = true)
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Two").assertIsFocused()
        touch()
        onNodeWithText("Two").assertIsNotFocused()
        androidKeyAfterTouch()
        onNodeWithText("Two").assertIsFocused()
    }

    /** On the desktop focus stays on the card through a click beside it; the arrow that ends the touch moves it on. */
    @Test
    fun theKeyThatEndsATouchMovesFocusWhereItGoes() = runComposeUiTest {
        screen()
        onNodeWithText("One").assertIsFocused()
        touch()
        onNodeWithText("One").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        onNodeWithText("Navigation").assertIsFocused()
    }

    /**
     * On the desktop, in a sheet's list that took focus as the sheet opened from a click: the arrow that ends the click's
     * touch mode moves focus on to the sheet's Refresh, where it stays; the list doesn't take it back.
     */
    @Test
    fun onTheDesktopTheKeyAfterAClickMovesFocusOutOfASheetsList() = runComposeUiTest {
        desktopSheetAfterAClick()
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * On the desktop, in a sheet that opened from a click: a key after a click on its Refresh, out of its list, leaves
     * focus where the click put it.
     */
    @Test
    fun onTheDesktopAKeyAfterAClickOnASheetsButtonLeavesFocusThere() = runComposeUiTest {
        desktopSheetAfterAClick()
        onNodeWithText("Refresh").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Keyboard, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * On the desktop, in a sheet that opened from a click: after a click on its Refresh, out of its list, an arrow the app
     * takes in a key handler of its own around the box, after [trackFocusVisibility] has seen it (to scroll the page),
     * ends touch mode and leaves focus on Refresh, though the box never sees the key.
     */
    @Test
    fun onTheDesktopAnArrowTheAppTakesAroundTheBoxAfterAClickLeavesFocusOnTheSheetsButton() = runComposeUiTest {
        var scrolls = 0
        desktopSheetAfterAClick(
            Modifier.onPreviewKeyEvent { event ->
                val scroll = event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown
                if (scroll) scrolls++
                scroll
            },
        )
        onNodeWithText("Refresh").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        runOnIdle {
            assertEquals(1, scrolls)
            assertEquals(InputMode.Keyboard, input.inputMode)
        }
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * On the desktop, in a window that ends touch mode itself as each key comes, before the app sees it (compose-dcomp's),
     * in a sheet that opened from a click: a key after a click on its Refresh, out of its list, leaves focus there.
     */
    @Test
    fun onTheDesktopAKeyAfterAClickInAWindowThatEndsTouchModeLeavesFocusOnTheSheetsButton() = runComposeUiTest {
        desktopSheetAfterAClick(
            window = Modifier.onPreviewKeyEvent {
                input.requestInputMode(InputMode.Keyboard)
                false
            },
        )
        onNodeWithText("Refresh").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Keyboard, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * On the desktop, in a sheet that opened from a click: after a click on its Refresh, a game controller's input the app
     * reads itself ([FocusVisibility.reportNonPointerInput]) ends touch mode and leaves focus on Refresh.
     */
    @Test
    fun onTheDesktopAControllersInputAfterAClickLeavesFocusOnTheSheetsButton() = runComposeUiTest {
        desktopSheetAfterAClick()
        onNodeWithText("Refresh").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
        runOnIdle { visibility.reportNonPointerInput() }
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Keyboard, input.inputMode) }
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * On the desktop, after a click beside the focused row: Enter takes the row away without ending touch mode, leaving
     * nothing focused; Tab then reaches no element, and Compose itself ends touch mode and focuses the window's first
     * element. No input of the app's ended the touch, so the list takes focus as it would have come on view.
     */
    @Test
    fun onTheDesktopATabThatReachesNoElementAfterAClickBringsTheListsFocus() = runComposeUiTest {
        desktopList()
        onNodeWithText("One").assertIsFocused()
        touch()
        onNodeWithText("One").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        runOnIdle {
            assertEquals(listOf("Two", "Three"), rows)
            assertEquals(InputMode.Touch, input.inputMode)
        }
        onNodeWithText("Navigation").assertIsNotFocused()
        onNodeWithText("Two").assertIsNotFocused()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Keyboard, input.inputMode) }
        onNodeWithText("Two").assertIsFocused()
    }

    /**
     * [onTheDesktopATabThatReachesNoElementAfterAClickBringsTheListsFocus] after an arrow the app counted, with the app's
     * [FocusVisibility] replaced (a new form factor's) while touch mode lasts: the new one has counted none of the app's
     * input, and the list still takes focus as Compose's Tab focuses the window's first element.
     */
    @Test
    fun onTheDesktopATabThatReachesNoElementAfterTheFocusVisibilityIsReplacedBringsTheListsFocus() = runComposeUiTest {
        desktopList()
        onNodeWithText("One").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Two").assertIsFocused()
        touch()
        visibility = FocusVisibility(false)
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Two").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        runOnIdle {
            assertEquals(listOf("One", "Three"), rows)
            assertEquals(InputMode.Touch, input.inputMode)
        }
        onNodeWithText("Navigation").assertIsNotFocused()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Keyboard, input.inputMode) }
        onNodeWithText("One").assertIsFocused()
    }

    /** Focus the user had walked to the navigation before a click moves on in it with the next key. */
    @Test
    fun focusOutsideTheScreenAsATouchBeganStaysOutside() = runComposeUiTest {
        screen()
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithText("Navigation").assertIsFocused()
        touch()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithText("Settings").assertIsFocused()
    }

    /** A field the user went to by key while the screen's rows were on their way keeps focus as they come. */
    @Test
    fun anElementFocusedWhileTheFallbackIsOnItsWayKeepsFocus() = runComposeUiTest {
        rows = emptyList()
        mainClock.autoAdvance = false
        screen(field = true)
        frames(2)
        onNodeWithText("Navigation").requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithText("Field").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Field").assertIsFocused()
    }

    /** A field the user clicked while the screen's rows were on their way keeps focus as they come, in touch mode. */
    @Test
    fun aFieldClickedWhileTheFallbackIsOnItsWayKeepsFocus() = runComposeUiTest {
        rows = emptyList()
        onView = false
        mainClock.autoAdvance = false
        screen(field = true)
        frames(2)
        touch()
        onView = true
        frames(2)
        onNodeWithText("Field").performMouseInput { click() }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("Field").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Field").assertIsFocused()
    }

    /** A dialog opening and closing while the screen's rows are on their way leaves focus where it gave it back. */
    @Test
    fun anOverlayClosingWhileTheFallbackIsOnItsWayEndsTheRequest() = runComposeUiTest {
        rows = emptyList()
        mainClock.autoAdvance = false
        screen(field = true)
        frames(2)
        onNodeWithText("Field").requestFocus()
        dialog = true
        frames(5)
        dialog = false
        frames(5)
        onNodeWithText("Field").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Field").assertIsFocused()
    }

    /** A dialog opening while the screen's rows are on their way keeps focus as they come: the request has ended. */
    @Test
    fun anOverlayOpeningWhileTheFallbackIsOnItsWayEndsTheRequest() = runComposeUiTest {
        rows = emptyList()
        mainClock.autoAdvance = false
        screen()
        frames(2)
        onNodeWithText("Settings").requestFocus()
        dialog = true
        frames(5)
        onNodeWithText("Dialog").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Dialog").assertIsFocused()
    }

    /** The screen's rows becoming ready behind a dialog already open leave focus in the dialog. */
    @Test
    fun aListBecomingReadyBehindAnOpenDialogLeavesFocusInIt() = runComposeUiTest {
        rows = emptyList()
        dialog = true
        mainClock.autoAdvance = false
        screen(waitForRows = true)
        frames(5)
        onNodeWithText("Dialog").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Dialog").assertIsFocused()
    }

    /** The key that ends a touch, with a dialog opened since over the screen, leaves focus in the dialog. */
    @Test
    fun leavingTouchModeUnderAnOpenDialogLeavesFocusInIt() = runComposeUiTest {
        onView = false
        mainClock.autoAdvance = false
        screen(androidTouch = true)
        frames(2)
        touch()
        onView = true
        frames(5)
        dialog = true
        frames(5)
        onNodeWithText("Dialog").assertIsFocused()
        runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        frames(10)
        onNodeWithText("Dialog").assertIsFocused()
    }

    /**
     * A sheet's own list, its restorer composed in the sheet (open over the app from the start): focus goes from the
     * sheet's first element, where the sheet put it as it opened, to the list's first row once the rows come.
     */
    @Test
    fun aListInAnOpenSheetTakesFocusAsItsRowsCome() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        rows = listOf("One", "Two")
        frames(5)
        onNodeWithText("One").assertIsFocused()
    }

    /** A sheet that opens with its list's rows there gives focus to the first row, not to its own first element. */
    @Test
    fun aListInASheetOpeningWithItsRowsTakesFocus() = runComposeUiTest {
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        onNodeWithText("One").assertIsFocused()
    }

    /** The top sheet's own list takes focus as its rows come, over another sheet. */
    @Test
    fun theTopSheetsListTakesFocusAsItsRowsCome() = runComposeUiTest {
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        onNodeWithText("One").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        upperRows = listOf("Five", "Six")
        frames(5)
        onNodeWithText("Five").assertIsFocused()
    }

    /**
     * A sheet's restorer waiting for its rows ends as another sheet opens over it: the rows coming leave focus in the
     * top sheet, and it stays ended once that sheet closes.
     */
    @Test
    fun aWaitingRestoreEndsAsASheetOpensOverIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(waitForRows = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Upper").assertIsFocused()
        upper = false
        frames(10)
        onNodeWithText("One").assertIsNotFocused()
    }

    /** A sheet's list becoming ready under another sheet takes no focus from it, nor once it closes. */
    @Test
    fun aListBecomingReadyUnderAnotherSheetLeavesFocusInIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Upper").assertIsFocused()
        upper = false
        frames(10)
        onNodeWithText("One").assertIsNotFocused()
    }

    /**
     * A sheet drawn outside a [FocusLayer] moves no focus of its list's while it is open, nor after another sheet opened
     * over it and closed: the rows coming after take no focus.
     */
    @Test
    fun aCloseEndsAWaitingRestoreInOverlaysSharingALayer() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(waitForRows = false, lowerLayer = false, upperLayer = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        upper = false
        frames(10)
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("One").assertIsNotFocused()
    }

    /** Neither sheet in a [FocusLayer]: the lower sheet's rows coming while the upper one has focus leave it there. */
    @Test
    fun rowsComingUnderAFocusedSheetOutsideALayerLeaveFocusInIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(lowerLayer = false, upperLayer = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Upper").assertIsFocused()
    }

    /** A sheet outside a [FocusLayer] over one in a layer: the lower sheet's rows coming leave focus in the upper one. */
    @Test
    fun rowsComingInALayerUnderAFocusedSheetOutsideOneLeaveFocusInIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(upperLayer = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Upper").assertIsFocused()
    }

    /**
     * A sheet in a [FocusLayer] over one outside a layer: the lower sheet's rows coming leave focus in the upper one,
     * whose own rows take it.
     */
    @Test
    fun aLayerOverASheetOutsideOneOwnsFocus() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(lowerLayer = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        upper = true
        frames(5)
        onNodeWithText("Upper").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Upper").assertIsFocused()
        upperRows = listOf("Five", "Six")
        frames(5)
        onNodeWithText("Five").assertIsFocused()
    }

    /** A notice that takes no focus, in a [FocusLayer] of its own, over a sheet: the sheet's rows take focus as they come. */
    @Test
    fun aSheetsListTakesFocusUnderANotice() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        notice = true
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        rows = listOf("One", "Two")
        frames(5)
        onNodeWithText("One").assertIsFocused()
    }

    /** A notice that takes no focus, drawn outside a [FocusLayer], over a sheet in one: the sheet's rows take focus. */
    @Test
    fun aSheetsListTakesFocusUnderANoticeOutsideALayer() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets(noticeLayer = false)
        frames(5)
        notice = true
        frames(5)
        rows = listOf("One", "Two")
        frames(5)
        onNodeWithText("One").assertIsFocused()
    }

    /** A line over a sheet, which takes focus without keeping it there: the sheet's rows coming leave focus in it. */
    @Test
    fun rowsComingUnderAFocusedLineLeaveFocusInIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        mainClock.autoAdvance = false
        sheets()
        frames(5)
        line = true
        frames(5)
        onNodeWithText("Line").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Line").assertIsFocused()
    }

    /**
     * A line over a sheet takes focus and gives it back to the sheet's Refresh between two of the sheet's frames, still
     * shown: the sheet's waiting restore has ended, and its rows coming after leave focus on Refresh.
     */
    @Test
    fun aLineTakingFocusForAMomentEndsTheRestoreUnderIt() = runComposeUiTest {
        rows = emptyList()
        lower = true
        lineTakesFocus = false
        mainClock.autoAdvance = false
        sheets(waitForRows = false)
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        line = true
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        runOnIdle {
            lineFocus.requestFocus()
            refreshFocus.requestFocus()
        }
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * A sheet's [FocusLayer] turning non-modal and back while focus stays in it keeps owning focus: its rows coming
     * after take focus, and so does the key that ends a touch after it turned modal again.
     */
    @Test
    fun aLayerChangingModeKeepsOwningItsFocus() = runComposeUiTest {
        rows = emptyList()
        mainClock.autoAdvance = false
        modeSheet()
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        sheetModal = false
        frames(5)
        onNodeWithText("Refresh").assertIsFocused()
        rows = listOf("One", "Two")
        frames(5)
        onNodeWithText("One").assertIsFocused()
        sheetModal = true
        frames(5)
        onNodeWithText("One").assertIsFocused()
        touch()
        frames(2)
        onNodeWithText("One").assertIsNotFocused()
        runOnIdle {
            input.requestInputMode(InputMode.Keyboard)
            refreshFocus.requestFocus()
        }
        frames(5)
        onNodeWithText("One").assertIsFocused()
    }

    /**
     * A sheet's restorer whose box is given a new host while touch mode is on: the key that ends the touch, with the
     * sheet's rows on their way, brings focus to them once they come.
     */
    @Test
    fun aRequestInALayerTakesFocusAfterANewHost() = runComposeUiTest {
        touchExitAfterANewHost(key = false)
        onNodeWithText("One").assertIsFocused()
    }

    /** As above, but a key the user presses on Refresh before the rows come ends that request: focus stays there. */
    @Test
    fun aKeyEndsARequestInALayerAfterANewHost() = runComposeUiTest {
        touchExitAfterANewHost(key = true)
        onNodeWithText("Refresh").assertIsFocused()
    }

    /**
     * A sheet that opens with its rows there, its effects starting as they are remembered (an immediate dispatcher):
     * its list's restorer finds the sheet's layer and gives focus to the first row.
     */
    @Test
    fun aSheetOpeningWithItsRowsTakesFocusWithEffectsStartingAtOnce() =
        runComposeUiTest(effectContext = UnconfinedTestDispatcher()) {
            sheets()
            waitForIdle()
            lower = true
            waitForIdle()
            onNodeWithText("One").assertIsFocused()
        }

    /** A touch after the key that ended the last one ends the request that key started. */
    @Test
    fun aTouchEndsTheRequestTheKeyBeforeItStarted() = runComposeUiTest {
        rows = emptyList()
        onView = false
        mainClock.autoAdvance = false
        screen()
        frames(2)
        touch()
        onView = true
        frames(2)
        onNodeWithText("Navigation").requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        frames(2)
        touch()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("One").assertIsNotFocused()
    }

    /** Focus an overlay gave back as it closed stays there as the screen's rows come in after. */
    @Test
    fun focusAnOverlayGaveBackStaysWhereItWent() = runComposeUiTest {
        rows = emptyList()
        mainClock.autoAdvance = false
        screen()
        frames(2)
        onNodeWithText("Settings").requestFocus()
        dialog = true
        frames(5)
        onNodeWithText("Dialog").assertIsFocused()
        dialog = false
        frames(5)
        onNodeWithText("Settings").assertIsFocused()
        rows = listOf("One", "Two")
        frames(10)
        onNodeWithText("Settings").assertIsFocused()
    }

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

    /** A click beside the elements: the input in touch mode. */
    private fun ComposeUiTest.touch() {
        onRoot().performMouseInput { click(Offset(width - 1f, height - 1f)) }
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
    }

    /**
     * Android's first key after a touch, which reaches no element (none has focus): the platform leaves touch mode and
     * puts focus on the window's first element, the navigation.
     */
    private fun ComposeUiTest.androidKeyAfterTouch() {
        runOnIdle {
            input.requestInputMode(InputMode.Keyboard)
            navigation.requestFocus()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.frames(count: Int) = repeat(count) { mainClock.advanceTimeByFrame() }

    /**
     * The app's Navigation under two sheets, each in a modal [FocusLayer] of its own unless not [lowerLayer] or
     * [upperLayer]: open while [lower] (Refresh over a list of [rows]) and while [upper] (Upper over a list of
     * [upperRows]), each list in a focus memory of its own, its first row the fallback, its restorer in the sheet, on no
     * screen ([ScreenFocus]). The upper list waits for its rows; the lower one too, unless not [waitForRows]. Over them
     * while [notice], a notice that takes no focus, in a [FocusLayer] unless not [noticeLayer]; over that while [line], a
     * line in a [FocusLayer] that takes focus as it shows (unless not [lineTakesFocus]), without keeping it.
     */
    private fun ComposeUiTest.sheets(
        waitForRows: Boolean = true,
        lowerLayer: Boolean = true,
        upperLayer: Boolean = true,
        noticeLayer: Boolean = true,
    ) = setContent {
        val host = remember { FocusHost(covered = { lower || upper }, overlayFocused = { line }) }
        FocusHostBox(
            host,
            overlays = {
                if (lower) {
                    TestDialog(lowerLayer) {
                        memory = rememberFocusMemory()
                        SheetList("Refresh", memory, rows, waitForRows, Modifier.focusRequester(refreshFocus))
                    }
                }
                if (upper) TestDialog(upperLayer) { SheetList("Upper", rememberFocusMemory(), upperRows, waitForRows = true) }
                if (notice) {
                    if (noticeLayer) FocusLayer(modal = false) { BasicText("Notice") } else BasicText("Notice")
                }
                if (line) {
                    FocusLayer(modal = false) {
                        Button("Line", modifier = Modifier.focusRequester(lineFocus))
                        LaunchedEffect(Unit) { if (lineTakesFocus) lineFocus.requestFocus() }
                    }
                }
            },
        ) {
            Button("Navigation")
        }
    }

    /**
     * The app's Navigation, as a desktop app draws it (its [visibility] provided; an arrow moves focus and ends touch
     * mode: [trackFocusVisibility], after the [window]'s key handling and followed by the app's own [keys]), and a click,
     * still in touch mode as the sheet opens over it: in a modal [FocusLayer], Refresh over a list of [rows] in a focus
     * memory of its own, its restorer in the sheet, ready at once, which gives the first row focus.
     */
    private fun ComposeUiTest.desktopSheetAfterAClick(keys: Modifier = Modifier, window: Modifier = Modifier) {
        setContent {
            input = LocalInputModeManager.current
            val host = remember { FocusHost(covered = { lower }) }
            CompositionLocalProvider(LocalFocusVisibility provides visibility) {
                FocusHostBox(
                    host,
                    window.trackFocusVisibility(visibility, tv = false).then(keys).arrowKeyFocus(),
                    overlays = {
                        if (lower) {
                            TestDialog {
                                memory = rememberFocusMemory()
                                SheetList("Refresh", memory, rows, waitForRows = false)
                            }
                        }
                    },
                ) {
                    Button("Navigation")
                }
            }
        }
        touch()
        lower = true
        waitForIdle()
        runOnIdle { assertEquals(InputMode.Touch, input.inputMode) }
        onNodeWithText("One").assertIsFocused()
    }

    /**
     * The app as a desktop app draws it (its [visibility] provided; an arrow moves focus and ends touch mode:
     * [trackFocusVisibility]), in no overlay and on no screen: Navigation, then [rows] in a focus memory, the first the
     * fallback, ready at once. A row's click (Enter, while it has focus) takes it away.
     */
    private fun ComposeUiTest.desktopList() = setContent {
        input = LocalInputModeManager.current
        CompositionLocalProvider(LocalFocusVisibility provides visibility) {
            TestApp(Modifier.trackFocusVisibility(visibility, tv = false).arrowKeyFocus()) {
                Column {
                    Button("Navigation")
                    memory = rememberFocusMemory()
                    for (row in rows) key(row) { Button(row, onClick = { rows = rows - row }, modifier = Modifier.rememberFocus(memory, row)) }
                    RestoreFocus(memory, ready = true, fallback = rows.firstOrNull())
                }
            }
        }
    }

    /**
     * [swapSheet] with its rows there, focus on the first; in touch mode the box is given a new host and the rows go
     * away; the key that ends the touch (focus on Refresh, as Android puts it on the sheet's first element), then, with
     * [key], a key pressed on Refresh; then the rows come back.
     */
    private fun ComposeUiTest.touchExitAfterANewHost(key: Boolean) {
        rows = listOf("One", "Two")
        mainClock.autoAdvance = false
        swapSheet()
        frames(5)
        onNodeWithText("One").assertIsFocused()
        touch()
        frames(2)
        onNodeWithText("One").assertIsNotFocused()
        generation = 1
        rows = emptyList()
        frames(2)
        runOnIdle {
            input.requestInputMode(InputMode.Keyboard)
            refreshFocus.requestFocus()
        }
        frames(2)
        onNodeWithText("Refresh").assertIsFocused()
        if (key) onRoot().performKeyInput { pressKey(Key.A) }
        frames(2)
        rows = listOf("One", "Two")
        frames(5)
    }

    /**
     * The app's Navigation under a sheet in a modal [FocusLayer], its box's host replaced as [generation] changes: Refresh
     * over a list of [rows] in a focus memory of its own, its restorer in the sheet, ready at once. The rows take no focus
     * in touch mode, as Android's clickable elements.
     */
    private fun ComposeUiTest.swapSheet() = setContent {
        input = LocalInputModeManager.current
        val host = remember(generation) { FocusHost(covered = { true }) }
        FocusHostBox(
            host,
            overlays = {
                FocusLayer(modal = true) {
                    val sheet = remember { FocusRequester() }
                    Column(Modifier.focusRequester(sheet).focusGroup()) {
                        memory = rememberFocusMemory()
                        val keys = Modifier.focusProperties { canFocus = input.inputMode != InputMode.Touch }
                        SheetList("Refresh", memory, rows, waitForRows = false, Modifier.focusRequester(refreshFocus), keys)
                    }
                    LaunchedEffect(Unit) { sheet.requestFocus() }
                }
            },
        ) {
            Button("Navigation")
        }
    }

    /**
     * The app's Navigation under a sheet (Refresh over a list of [rows], waiting for them, in a focus memory of its own,
     * its restorer in the sheet) in a [FocusLayer], modal while [sheetModal] (else a line that has focus). The rows take
     * no focus in touch mode, as Android's clickable elements.
     */
    private fun ComposeUiTest.modeSheet() = setContent {
        input = LocalInputModeManager.current
        val host = remember { FocusHost(covered = { sheetModal }, overlayFocused = { !sheetModal }) }
        FocusHostBox(
            host,
            overlays = {
                TestDialog(modal = sheetModal) {
                    memory = rememberFocusMemory()
                    val keys = Modifier.focusProperties { canFocus = input.inputMode != InputMode.Touch }
                    SheetList("Refresh", memory, rows, waitForRows = true, Modifier.focusRequester(refreshFocus), keys)
                }
            },
        ) {
            Button("Navigation")
        }
    }

    /**
     * [first] (with [firstModifier]), then [rows] in [memory] (with [rowModifier]), and their restorer, ready once there
     * are rows if [waitForRows], else at once.
     */
    @Composable
    private fun SheetList(
        first: String,
        memory: FocusMemory,
        rows: List<String>,
        waitForRows: Boolean,
        firstModifier: Modifier = Modifier,
        rowModifier: Modifier = Modifier,
    ) {
        Button(first, modifier = firstModifier)
        for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row).then(rowModifier)) }
        RestoreFocus(memory, ready = !waitForRows || rows.isNotEmpty(), fallback = rows.firstOrNull())
    }

    /**
     * The navigation (Navigation over Settings, an overlay opener), then a screen of [rows] in a focus memory, its first
     * the fallback, on view while [onView], and a text [field] above the rows. A key moving through it by focus ends
     * touch mode, as on the desktop ([trackFocusVisibility]); with [androidTouch] the rows take no focus in touch mode,
     * as Android's clickable elements. A dialog opens over it while [dialog]. With [waitForRows] the restorer is ready
     * only once there are rows.
     */
    private fun ComposeUiTest.screen(
        androidTouch: Boolean = false,
        field: Boolean = false,
        waitForRows: Boolean = false,
    ) = setContent {
        TestApp(dialog = dialog, dialogContent = { Button("Dialog") }) {
            input = LocalInputModeManager.current
            val visibility = remember { FocusVisibility(false) }
            Row(Modifier.trackFocusVisibility(visibility, tv = false).arrowKeyFocus()) {
                Column {
                    CompositionLocalProvider(LocalOverlayOpeners provides false) { Button("Navigation", modifier = Modifier.focusRequester(navigation)) }
                    Button("Settings")
                }
                val screen = remember { ScreenFocus { onView } }
                Box(screen.modifier.focusGate { onView }) {
                    CompositionLocalProvider(LocalScreenFocus provides screen) {
                        memory = rememberFocusMemory()
                        Column {
                            if (field) BasicTextField("Field", {})
                            val keys = Modifier.focusProperties { canFocus = !androidTouch || input.inputMode != InputMode.Touch }
                            for (row in rows) key(row) { Button(row, modifier = Modifier.rememberFocus(memory, row).then(keys)) }
                        }
                        val ready = !waitForRows || rows.isNotEmpty()
                        RestoreFocus(memory, ready = ready, fallback = rows.firstOrNull(), remembered = remembered)
                    }
                }
            }
        }
    }
}
