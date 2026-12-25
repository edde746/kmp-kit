package dev.edde746.focus

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.allCaps
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.launch

/**
 * Focus shows from a key that moves through the app by focus until a press of the mouse or a touch (or, with the cursor
 * hidden, a move of the mouse). A text field that waits for Select takes the remote's keys only from Select on, and
 * again once its on-screen keyboard is put away. A slider moves by a twentieth of its range a key.
 */
@OptIn(ExperimentalTestApi::class)
class KeyboardFocusTest {
    private var visibility by mutableStateOf(FocusVisibility(initial = false))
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

    /** On Android TV the system makes up pointer input from the remote: it doesn't hide focus. */
    @Test
    fun onAndroidTvAPointerPressLeavesFocusShowing() = runComposeUiTest {
        app(tv = true, android = true)
        onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("First").performMouseInput { click() }
        runOnIdle { assertTrue(visibility.visible) }
    }

    /** The app's [FocusVisibility] replaced (a new form factor's) while an element that owns the arrows has focus. */
    @Test
    fun anElementOwnsTheArrowsAlsoForAFocusVisibilityReplacedMeanwhile() = runComposeUiTest {
        app()
        runOnIdle { video.requestFocus() }
        visibility = FocusVisibility(initial = false)
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        assertFalse(visibility.visible)
    }

    /** The theme's focus layer follows the [FocusVisibility] provided now, not the one the element was composed with. */
    @Test
    fun theIndicationFollowsAReplacedFocusVisibility() = runComposeUiTest {
        val shown = mutableListOf<Interaction>()
        val theme = object : IndicationNodeFactory {
            override fun create(interactionSource: InteractionSource) = object : Modifier.Node() {
                override fun onAttach() {
                    coroutineScope.launch { interactionSource.interactions.collect { shown += it } }
                }
            }

            override fun equals(other: Any?) = other === this

            override fun hashCode() = 0
        }
        val source = MutableInteractionSource()
        val element = FocusRequester()
        setContent {
            CompositionLocalProvider(LocalFocusVisibility provides visibility) {
                Box(Modifier.size(40.dp).indication(source, remember { FocusVisibleIndication(theme) }).focusRequester(element).focusable(interactionSource = source))
            }
        }
        runOnIdle { element.requestFocus() }
        runOnIdle { assertEquals(emptyList(), shown) }
        visibility = FocusVisibility(initial = true)
        waitForIdle()
        runOnIdle { assertTrue(shown.single() is FocusInteraction.Focus) }
        visibility.visible = false
        waitForIdle()
        runOnIdle { assertTrue(shown.last() is FocusInteraction.Unfocus) }
    }

    /** The keyboard coming up over a focused field: the field is scrolled above it, and not composed again for it. */
    @Test
    fun aFocusedFieldStaysAboveTheKeyboardWithoutComposingAgain() = runComposeUiTest {
        var height by mutableIntStateOf(0)
        val keyboard = object : WindowInsets {
            override fun getLeft(density: Density, layoutDirection: LayoutDirection) = 0
            override fun getTop(density: Density) = 0
            override fun getRight(density: Density, layoutDirection: LayoutDirection) = 0
            override fun getBottom(density: Density) = height
        }
        var compositions = 0
        setContent {
            Box(Modifier.size(300.dp).windowInsetsPadding(keyboard)) {
                Column(Modifier.fillMaxSize().testTag("page").verticalScroll(rememberScrollState())) {
                    Box(Modifier.size(300.dp, 200.dp))
                    KeyboardField(keyboard) { compositions++ }
                    Box(Modifier.size(300.dp, 200.dp))
                }
            }
        }
        onNodeWithTag("field").requestFocus()
        waitForIdle()
        val before = compositions
        for (step in 1..5) {
            height = step * 30
            waitForIdle()
        }
        assertEquals(before, compositions)
        val field = onNodeWithTag("field").fetchSemanticsNode().boundsInRoot
        val page = onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
        assertTrue(field.height > 0f && field.bottom <= page.bottom, "$field isn't above the keyboard, in $page")
    }

    @Composable
    private fun KeyboardField(keyboard: WindowInsets, onCompose: () -> Unit) {
        SideEffect(onCompose)
        BasicTextField(rememberTextFieldState("Text"), Modifier.size(300.dp, 40.dp).inViewAboveKeyboard(keyboard).testTag("field"))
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

    /**
     * A hardware keyboard's characters go into a waiting field from the first on, in order though the field turns
     * editable only a frame later, and through the field's own input transformation.
     */
    @OptIn(InternalComposeUiApi::class)
    @Test
    fun whatAKeyboardTypesGoesIntoAWaitingField() = runComposeUiTest {
        val text = TextFieldState("Text", TextRange(1, 4))
        val capitals = InputTransformation.allCaps(Locale("en"))
        setContent {
            Remote {
                keyboard = rememberKeyboardOnSelect(waitsForSelect = true)
                BasicTextField(
                    text,
                    Modifier.then(keyboard.modifier).remoteLeavesField(text, keyboard, capitals).testTag("field"),
                    readOnly = keyboard.readOnly,
                    inputTransformation = capitals,
                )
            }
        }
        onNodeWithTag("field").requestFocus()
        waitForIdle()
        mainClock.autoAdvance = false
        // As a window sends it: the character in an event of its own.
        for (char in "wo") onNodeWithTag("field").performKeyPress(KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = char.code))
        assertEquals("TWO", text.text.toString())
        assertEquals(TextRange(3), text.selection)
        mainClock.autoAdvance = true
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /** Backspace in a waiting field deletes the selection, then the character before the cursor; at the start nothing. */
    @OptIn(InternalComposeUiApi::class)
    @Test
    fun aKeyboardsBackspaceDeletesInAWaitingField() = runComposeUiTest {
        val text = TextFieldState("a\uD83D\uDE00bcd", TextRange(3, 6))
        setContent {
            Remote {
                keyboard = rememberKeyboardOnSelect(waitsForSelect = true)
                BasicTextField(text, Modifier.then(keyboard.modifier).remoteLeavesField(text, keyboard).testTag("field"), readOnly = keyboard.readOnly)
            }
        }
        onNodeWithTag("field").requestFocus()
        waitForIdle()
        mainClock.autoAdvance = false
        for (left in listOf("a\uD83D\uDE00", "a")) {
            onNodeWithTag("field").performKeyPress(KeyEvent(Key.Backspace, KeyEventType.KeyDown))
            assertEquals(left, text.text.toString())
            assertEquals(TextRange(left.length), text.selection)
        }
        mainClock.autoAdvance = true
        runOnIdle { assertFalse(keyboard.readOnly) }

        runOnIdle {
            text.edit { placeCursorBeforeCharAt(0) }
            keyboard.keyboardVisible(true)
            keyboard.keyboardVisible(false)
        }
        runOnIdle { assertTrue(keyboard.readOnly) }
        onNodeWithTag("field").performKeyPress(KeyEvent(Key.Backspace, KeyEventType.KeyDown))
        runOnIdle {
            assertEquals("a", text.text.toString())
            assertTrue(keyboard.readOnly)
        }
    }

    /** A mouse's click on a waiting field raises its keyboard, as Select does. */
    @Test
    fun aClickStartsTyping() = runComposeUiTest {
        waitingField()
        onNodeWithTag("field").performMouseInput { click() }
        onNodeWithTag("field").assertIsFocused()
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /** A finger rarely rests: a tap that moves less than the touch slop is one still. */
    @Test
    fun aTapThatMovesALittleStartsTyping() = runComposeUiTest {
        focusedFieldInASheet()
        onNodeWithTag("field").performTouchInput {
            down(center)
            moveBy(Offset(0f, viewConfiguration.touchSlop / 2))
            up()
        }
        runOnIdle { assertFalse(keyboard.readOnly) }
    }

    /** Though it comes back to where it began. */
    @Test
    fun aDragPastTheSlopLeavesAFieldWaiting() = runComposeUiTest {
        focusedFieldInASheet()
        assertKeepsWaiting {
            down(center)
            moveBy(Offset(viewConfiguration.touchSlop + 5f, 0f))
            moveBy(Offset(-viewConfiguration.touchSlop - 5f, 0f))
            up()
        }
    }

    /** The field moves with the finger, which so stays where it was on the field. */
    @Test
    fun aDragThatScrollsTheSheetLeavesAFieldWaiting() = runComposeUiTest {
        val scroll = focusedFieldInASheet()
        assertKeepsWaiting {
            down(center)
            repeat(4) { moveBy(Offset(0f, -viewConfiguration.touchSlop / 2)) }
            up()
        }
        runOnIdle { assertTrue(scroll.value > 0) }
    }

    /** Before the field sees it, or after, which takes a press and its release itself but not a small move. */
    @Test
    fun aPressTheParentConsumesLeavesAFieldWaiting() = runComposeUiTest {
        val passes = listOf(PointerEventPass.Initial, PointerEventPass.Main)
        var consumeIn = PointerEventPass.Initial
        focusedFieldInASheet(
            Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        for (pass in passes) {
                            val changes = awaitPointerEvent(pass).changes
                            if (pass == consumeIn) changes.forEach { it.consume() }
                        }
                    }
                }
            },
        )
        for (pass in passes) {
            consumeIn = pass
            assertKeepsWaiting {
                down(center)
                moveBy(Offset(0f, 2f))
                up()
            }
        }
    }

    /** By less than the slop, and though it is let go inside. */
    @Test
    fun aPressThatLeavesTheBoundsLeavesAFieldWaiting() = runComposeUiTest {
        focusedFieldInASheet()
        onNodeWithTag("field").performMouseInput {
            moveTo(Offset(2f, 50f))
            press()
            moveTo(Offset(-2f, 50f))
            moveTo(Offset(2f, 50f))
            release()
        }
        runOnIdle { assertTrue(keyboard.readOnly) }
    }

    /** As Android cancels one; the test API's own cancel does nothing on the desktop. */
    @OptIn(InternalComposeUiApi::class)
    @Test
    fun aCancelledPressLeavesAFieldWaiting() = runComposeUiTest {
        focusedFieldInASheet()
        onNodeWithTag("field").performTouchInput { down(center) }
        runOnIdle { (this as SkikoComposeUiTest).scene.cancelPointerInput() }
        runOnIdle { assertTrue(keyboard.readOnly) }
    }

    @Test
    fun aSecondFingerLeavesAFieldWaiting() = runComposeUiTest {
        focusedFieldInASheet()
        assertKeepsWaiting {
            down(0, center)
            down(1, center + Offset(30f, 0f))
            up(1)
            up(0)
        }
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

    /** On Android the on-screen keyboard would take the remote's keys: the field waits for Select. */
    @Test
    fun onAndroidARemotesFieldWaitsForSelect() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalDesktopApp provides false) {
                Remote {
                    keyboard = rememberKeyboardOnSelect()
                    BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).testTag("field"), readOnly = keyboard.readOnly)
                }
            }
        }
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertTrue(keyboard.readOnly) }
        onNodeWithTag("field").performKeyInput { pressKey(Key.DirectionCenter) }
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
    private fun ComposeUiTest.app(
        tv: Boolean = false,
        ownsVertical: Boolean = true,
        hiddenCursor: PointerIcon? = null,
        android: Boolean = false,
    ) {
        setContent {
            CompositionLocalProvider(LocalFocusVisibility provides visibility, LocalDesktopApp provides !android) {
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

    /** A waiting field, focused already, 200 by 100 in a sheet that scrolls; [parent] is around the field. */
    private fun ComposeUiTest.focusedFieldInASheet(parent: Modifier = Modifier): ScrollState {
        val scroll = ScrollState(0)
        setContent {
            Remote {
                keyboard = rememberKeyboardOnSelect(waitsForSelect = true)
                Column(Modifier.size(300.dp).verticalScroll(scroll)) {
                    Box(parent) {
                        BasicTextField(rememberTextFieldState("Text"), Modifier.then(keyboard.modifier).size(200.dp, 100.dp).testTag("field"), readOnly = keyboard.readOnly)
                    }
                    Box(Modifier.size(200.dp, 1000.dp))
                }
            }
        }
        onNodeWithTag("field").requestFocus()
        runOnIdle { assertTrue(keyboard.readOnly) }
        return scroll
    }

    private fun ComposeUiTest.assertKeepsWaiting(gesture: TouchInjectionScope.() -> Unit) {
        onNodeWithTag("field").performTouchInput(gesture)
        onNodeWithTag("field").assertIsFocused()
        runOnIdle { assertTrue(keyboard.readOnly) }
    }

    @Composable
    private fun Remote(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalPrimaryInput provides PrimaryInput.Remote, content = content)
    }
}
