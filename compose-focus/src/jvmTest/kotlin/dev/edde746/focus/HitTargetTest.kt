package dev.edde746.focus

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On a touch screen a control drawn smaller than 48 dp (a 40 dp icon button) has bounds of at least 48 dp, centred on
 * what it draws, while its row lays it out at its drawn size. Elsewhere its bounds are what it draws.
 */
@OptIn(ExperimentalTestApi::class)
class HitTargetTest {
    @Test
    fun onATouchScreenASmallControlHas48DpBoundsAndKeepsItsDrawnSizeAndPlace() = runSkikoComposeUiTest(size = Size(400f, 400f), density = Density(2f)) {
        controls(PrimaryInput.Touch)
        val wrong = mutableListOf<String>()
        val control = dp(hasClickAction())
        if (control.width < 48f || control.height < 48f) wrong += "the control's bounds are ${control.width} × ${control.height} dp, under 48"
        val before = dp(hasTestTag("before"))
        val after = dp(hasTestTag("after"))
        // Its row lays it out at its drawn 40 dp, and its bounds are centred there.
        if (abs(after.left - before.right - 40f) > 0.5f) wrong += "the control takes ${after.left - before.right} dp of its row, not 40"
        val place = (before.right + after.left) / 2
        if (abs(control.center.x - place) > 0.5f) wrong += "the control's bounds are centred at ${control.center.x} dp, not on its place at $place"
        // The row is as tall as the drawn control: what follows it starts 40 dp down.
        val below = dp(hasTestTag("below"))
        if (abs(below.top - 40f) > 0.5f) wrong += "the row takes ${below.top} dp, not 40"
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun withARemoteASmallControlKeepsItsDrawnBounds() = runSkikoComposeUiTest(size = Size(400f, 400f), density = Density(2f)) {
        controls(PrimaryInput.Remote)
        val control = dp(hasClickAction())
        assertEquals(40f, control.width)
        assertEquals(40f, control.height)
    }

    /** Where the app provides no input, the desktop's is the pointer: a small control keeps its drawn bounds. */
    @Test
    fun onTheDesktopWithoutAProvidedInputASmallControlKeepsItsDrawnBounds() = runSkikoComposeUiTest(size = Size(400f, 400f), density = Density(2f)) {
        controls(null)
        val control = dp(hasClickAction())
        assertEquals(40f, control.width)
        assertEquals(40f, control.height)
    }

    /** A 40 dp control with a [HitTarget] between two spacers, in a window whose input is [input] (null: the platform's). */
    private fun ComposeUiTest.controls(input: PrimaryInput?) = setContent {
        CompositionLocalProvider(LocalPrimaryInput provides input) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.size(20.dp).testTag("before"))
                    SmallControl()
                    Spacer(Modifier.size(20.dp).testTag("after"))
                }
                Spacer(Modifier.size(20.dp).testTag("below"))
            }
        }
    }

    /** A control drawn 40 dp across, its [HitTarget]'s bounds before its click handling and its square after it. */
    @Composable
    private fun SmallControl() {
        val target = rememberHitTarget()
        Box((target?.bounds ?: Modifier).clickable {}.then(target?.square ?: Modifier).size(40.dp))
    }

    /** The bounds of the node [matcher] finds, in dp (the window has twice the pixels). */
    private fun ComposeUiTest.dp(matcher: SemanticsMatcher): Rect {
        val px = onNode(matcher).fetchSemanticsNode().boundsInRoot
        return Rect(px.left / 2, px.top / 2, px.right / 2, px.bottom / 2)
    }
}
