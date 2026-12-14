package dev.edde746.touch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TouchFramesTest {
    private val window = 0x1000L
    private val wall = 1_700_000_000_000L
    private var next = 1L
    private val frames = TouchFrames(nextPointer = { next++ }, now = { wall })

    @Test
    fun aTapIsADownAndAnUpOfOnePointerOnTheWallClock() {
        frames.down(5000, window, id = 0, x = 10.5, y = 20.0)
        assertEquals(listOf(TouchChange(1, TouchAction.Down, window, 10.5, 20.0, wall)), frames.frame())
        frames.motion(5016, 0, 12.0, 20.0)
        frames.up(5080, id = 0)
        assertEquals(
            listOf(TouchChange(1, TouchAction.Move, window, 12.0, 20.0, wall + 16), TouchChange(1, TouchAction.Up, window, 0.0, 0.0, wall + 80)),
            frames.frame(),
        )
        assertTrue(frames.frame().isEmpty())
    }

    @Test
    fun anIdLiftedAndDownAgainInOneFrameIsTwoContacts() {
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.frame()
        frames.up(5010, 0)
        frames.down(5010, window, 0, 50.0, 50.0)
        frames.motion(5010, 0, 52.0, 50.0)
        assertEquals(
            listOf(
                TouchChange(1, TouchAction.Up, window, 0.0, 0.0, wall + 10),
                TouchChange(2, TouchAction.Down, window, 50.0, 50.0, wall + 10),
                TouchChange(2, TouchAction.Move, window, 52.0, 50.0, wall + 10),
            ),
            frames.frame(),
        )
    }

    @Test
    fun aGestureKeepsItsTimesAcrossTheClockWrapping() {
        frames.down(0xFFFF_FFF0L, window, 0, 1.0, 1.0)
        frames.motion(0x10L, 0, 2.0, 1.0)
        frames.up(0x30L, 0)
        assertEquals(listOf(wall, wall + 32, wall + 64), frames.frame().map { it.timeMillis })
    }

    @Test
    fun eachGestureStartsOnTheWallClockAgain() {
        var now = wall
        val frames = TouchFrames(nextPointer = { next++ }, now = { now })
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.up(5050, 0)
        frames.frame()
        now += 900_000
        frames.down(20, window, 0, 1.0, 1.0)
        assertEquals(now, frames.frame().single().timeMillis)
    }

    @Test
    fun seatsSharingTheCounterNeverShareAPointer() {
        val other = TouchFrames(nextPointer = { next++ }, now = { wall })
        frames.down(5000, window, 0, 1.0, 1.0)
        other.down(9000, window, 0, 2.0, 2.0)
        assertEquals(listOf(1L, 2L), (frames.frame() + other.frame()).map { it.pointer })
    }

    @Test
    fun aCancelNamesEveryContactAndEndsThem() {
        frames.down(5000, window, 0, 1.0, 1.0)
        frames.frame()
        frames.down(5010, window, 1, 2.0, 2.0)
        assertEquals(setOf(1L, 2L), frames.cancel())
        frames.motion(5020, 0, 5.0, 5.0)
        frames.up(5030, 1)
        assertTrue(frames.frame().isEmpty())
    }

    @Test
    fun aTouchOnASurfaceAlreadyGoneIsIgnored() {
        frames.down(5000, 0L, 0, 1.0, 1.0)
        frames.motion(5010, 0, 2.0, 2.0)
        frames.up(5020, 0)
        assertTrue(frames.frame().isEmpty())
    }
}
