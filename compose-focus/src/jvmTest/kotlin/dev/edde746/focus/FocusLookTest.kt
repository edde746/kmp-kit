package dev.edde746.focus

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Artwork and controls grow by their own scales, a look provided anew applies to an element already focused, a look
 * that doesn't animate grows at once, and the reach a look reports covers what any of its elements draws outside its
 * bounds. The window has one pixel per dp; a focused 100 dp square grown by 6 % draws 106 px across.
 */
@OptIn(ExperimentalTestApi::class)
class FocusLookTest {
    private val element = FocusRequester()
    private val elsewhere = FocusRequester()
    private var look by mutableStateOf(FocusLook(LocalRing))

    @Test
    fun artworkGrowsByItsOwnScale() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, artworkScale = 1.06f)
        square(Modifier.focusRing(RectangleShape))
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(106, drawnWidth())
    }

    @Test
    fun aControlDoesNotGrowByTheArtworksScale() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, artworkScale = 1.06f)
        square(Modifier.focusGrowth(RectangleShape))
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(100, drawnWidth())
    }

    @Test
    fun controlsGrowByTheirOwnScale() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, controlScale = 1.06f)
        square(Modifier.focusGrowth(RectangleShape))
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(106, drawnWidth())
    }

    @Test
    fun artworkDoesNotGrowByTheControlsScale() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, controlScale = 1.06f)
        square(Modifier.focusRing(RectangleShape))
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(100, drawnWidth())
    }

    /** The window turns into a 10-foot view while a poster has focus: the poster grows then, not at its next focus. */
    @Test
    fun aLookProvidedWhileFocusedAppliesAtOnce() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        square(Modifier.focusRing(RectangleShape))
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(100, drawnWidth())

        look = FocusLook(LocalRing, artworkScale = 1.06f)
        waitForIdle()
        assertEquals(106, drawnWidth())

        look = FocusLook(LocalRing)
        waitForIdle()
        assertEquals(100, drawnWidth())
    }

    /** Reduced motion: the element is grown on the first frame after it takes focus, not over the animation's frames. */
    @Test
    fun aLookThatDoesNotAnimateGrowsAtOnce() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, artworkScale = 1.06f, animate = false)
        square(Modifier.focusRing(RectangleShape))
        mainClock.autoAdvance = false
        runOnIdle { element.requestFocus() }
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        assertEquals(106, drawnWidth())
    }

    /** Focus that comes and goes before the growth has begun to run (two requests in one frame) leaves nothing grown. */
    @Test
    fun focusThatPassesOverAnElementInOneFrameLeavesItUngrown() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, artworkScale = 1.06f)
        square(Modifier.focusRing(RectangleShape))
        runOnIdle {
            element.requestFocus()
            elsewhere.requestFocus()
        }
        waitForIdle()
        assertEquals(100, drawnWidth())
        runOnIdle { element.requestFocus() }
        waitForIdle()
        runOnIdle {
            elsewhere.requestFocus()
            element.requestFocus()
        }
        waitForIdle()
        assertEquals(106, drawnWidth())
    }

    /** A ring told its focus from outside, then left to follow the element's own. */
    @Test
    fun aRingNoLongerToldItsFocusFollowsTheElements() = runSkikoComposeUiTest(size = Size(200f, 200f), density = Density(1f)) {
        look = FocusLook(LocalRing, artworkScale = 1.06f)
        var told by mutableStateOf(true)
        square { if (told) Modifier.focusRing(RectangleShape, focused = false) else Modifier.focusRing(RectangleShape) }
        runOnIdle { element.requestFocus() }
        waitForIdle()
        assertEquals(100, drawnWidth())
        told = false
        waitForIdle()
        assertEquals(106, drawnWidth())
        runOnIdle { elsewhere.requestFocus() }
        waitForIdle()
        assertEquals(100, drawnWidth())
    }

    @Test
    fun theReachCoversEveryLook() {
        // Nothing grows: a control's ring, 2 dp out, 2 dp wide.
        assertEquals(4.dp, FocusLook(LocalRing).reach)
        // Artwork grows (at most 8 dp a side); its ring lies inside it.
        assertEquals(8.dp, FocusLook(LocalRing, artworkScale = 1.06f).reach)
        // A control grows, its ring outside that.
        assertEquals(12.dp, FocusLook(LocalRing, controlScale = 1.06f).reach)
        assertEquals(13.dp, FocusLook(LocalRing, ring = 3.dp, artworkScale = 1.1f, controlScale = 1.06f).reach)
    }

    /** A 100 dp red square, [indication] before its focus target, centred in a white window, under [look]. */
    private fun ComposeUiTest.square(indication: Modifier) = square { indication }

    private fun ComposeUiTest.square(indication: () -> Modifier) = setContent {
        CompositionLocalProvider(LocalFocusLook provides look) {
            Box(Modifier.focusRequester(elsewhere).focusable())
            Box(Modifier.size(200.dp).background(Color.White), contentAlignment = Alignment.Center) {
                Box(indication().focusRequester(element).focusable().size(100.dp).background(Color.Red))
            }
        }
    }

    /** How many pixels across the window's middle row anything but white is drawn. */
    private fun ComposeUiTest.drawnWidth(): Int {
        val pixels = onRoot().captureToImage().toPixelMap()
        val row = pixels.height / 2
        return (0 until pixels.width).count { pixels[it, row] != Color.White }
    }
}

private val LocalRing = compositionLocalOf { Color.Black }
