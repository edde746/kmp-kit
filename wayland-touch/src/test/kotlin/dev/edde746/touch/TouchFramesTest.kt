package dev.edde746.touch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TouchFramesTest {
    private val window = 0x1000L
    private val popup = 0x2000L

    /** wl_touch's clock reads 5000 ms where the wall clock reads 1_700_000_000_000. */
    private val frames = TouchFrames(now = { 1_700_000_000_000L })

    private fun at(time: Long) = time - 5000 + 1_700_000_000_000L

    @Test
    fun aTapPressesAndReleasesOnePointerOnTheWallClock() {
        frames.down(5000, window, id = 0, x = 10.5, y = 20.0)
        assertEquals(listOf(TouchEvent(window, TouchAction.Press, listOf(TouchPoint(1, 10.5, 20.0, true)), at(5000))), frames.frame())
        frames.up(5080, id = 0)
        assertEquals(listOf(TouchEvent(window, TouchAction.Release, listOf(TouchPoint(1, 10.5, 20.0, false)), at(5080))), frames.frame())
    }

    @Test
    fun aSwipeMovesThePointerItPressed() {
        frames.down(5000, window, 3, 100.0, 300.0)
        frames.frame()
        frames.motion(5016, 3, 100.0, 260.0)
        assertEquals(listOf(TouchEvent(window, TouchAction.Move, listOf(TouchPoint(1, 100.0, 260.0, true)), at(5016))), frames.frame())
        frames.motion(5032, 3, 100.0, 200.0)
        frames.up(5040, 3)
        assertEquals(
            listOf(
                TouchEvent(window, TouchAction.Move, listOf(TouchPoint(1, 100.0, 200.0, true)), at(5040)),
                TouchEvent(window, TouchAction.Release, listOf(TouchPoint(1, 100.0, 200.0, false)), at(5040)),
            ),
            frames.frame(),
        )
    }

    @Test
    fun eachEventCarriesEveryPointerDownAndALiftedOneLeavesTheNext() {
        frames.down(5000, window, 0, 10.0, 10.0)
        frames.frame()
        frames.down(5010, window, 1, 50.0, 50.0)
        assertEquals(
            listOf(TouchEvent(window, TouchAction.Press, listOf(TouchPoint(1, 10.0, 10.0, true), TouchPoint(2, 50.0, 50.0, true)), at(5010))),
            frames.frame(),
        )
        frames.up(5020, 0)
        assertEquals(
            listOf(TouchEvent(window, TouchAction.Release, listOf(TouchPoint(1, 10.0, 10.0, false), TouchPoint(2, 50.0, 50.0, true)), at(5020))),
            frames.frame(),
        )
        frames.motion(5030, 1, 60.0, 50.0)
        assertEquals(listOf(TouchEvent(window, TouchAction.Move, listOf(TouchPoint(2, 60.0, 50.0, true)), at(5030))), frames.frame())
    }

    @Test
    fun aPointerThatWentDownInTheFrameIsPressedWhereItMovedNotMoved() {
        frames.down(5000, window, 0, 10.0, 10.0)
        frames.motion(5004, 0, 12.0, 10.0)
        assertEquals(listOf(TouchEvent(window, TouchAction.Press, listOf(TouchPoint(1, 12.0, 10.0, true)), at(5004))), frames.frame())
    }

    @Test
    fun aReusedIdIsANewPointerAndNoneIsTheMousePointer() {
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.up(5000, 0)
        val first = frames.frame()
        frames.down(5100, window, 0, 1.0, 1.0)
        val second = frames.frame()
        assertEquals(listOf(1L, 1L), first.map { it.pointers.single().pointer })
        assertEquals(2L, second.single().pointers.single().pointer)
    }

    @Test
    fun aCancelEndsEveryTouchAndNamesTheirSurfaces() {
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.down(5000, popup, 1, 2.0, 2.0)
        frames.frame()
        assertEquals(setOf(window, popup), frames.cancel())
        frames.motion(5010, 0, 5.0, 5.0)
        frames.up(5020, 1)
        assertTrue(frames.frame().isEmpty())
    }

    @Test
    fun touchesOnTwoSurfacesAreEventsOfTheirOwn() {
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.down(5000, popup, 1, 2.0, 2.0)
        assertEquals(
            listOf(
                TouchEvent(window, TouchAction.Press, listOf(TouchPoint(1, 1.0, 1.0, true)), at(5000)),
                TouchEvent(popup, TouchAction.Press, listOf(TouchPoint(2, 2.0, 2.0, true)), at(5000)),
            ),
            frames.frame(),
        )
    }

    @Test
    fun aTouchOnASurfaceAlreadyGoneIsIgnored() {
        frames.down(5000, 0L, 0, 1.0, 1.0)
        frames.motion(5010, 0, 2.0, 2.0)
        frames.up(5020, 0)
        assertTrue(frames.frame().isEmpty())
    }

    @Test
    fun eachGestureIsPutOnTheWallClockAsItStarts() {
        var wall = 1_700_000_000_000L
        val frames = TouchFrames(now = { wall })
        frames.down(5000, window, 0, 1.0, 1.0)
        assertEquals(wall, frames.frame().single().timeMillis)
        frames.up(5050, 0)
        assertEquals(wall + 50, frames.frame().single().timeMillis)
        // wl_touch's 32-bit clock wrapped meanwhile.
        wall += 900_000
        frames.down(20, window, 0, 1.0, 1.0)
        frames.frame()
        frames.up(70, 0)
        assertEquals(wall + 50, frames.frame().single().timeMillis)
    }
}
