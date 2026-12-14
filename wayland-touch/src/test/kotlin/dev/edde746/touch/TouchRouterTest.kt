package dev.edde746.touch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TouchRouterTest {
    /** The windows' surfaces, by target; surface 0x100 is the main window's. */
    private val surfaces = mutableMapOf("main" to 0x100L, "other" to 0x200L)
    private val router = TouchRouter(
        resolve = { surface -> surfaces.entries.firstOrNull { it.value == surface }?.key },
        surfaceOf = { surfaces[it] ?: 0L },
        place = { _, x, y -> x.toFloat() to y.toFloat() },
    )

    private fun down(pointer: Long, x: Double, y: Double, surface: Long = 0x100, time: Long = 0) =
        TouchChange(pointer, TouchAction.Down, surface, x, y, time)

    private fun move(pointer: Long, x: Double, y: Double, time: Long = 0) = TouchChange(pointer, TouchAction.Move, 0x100, x, y, time)
    private fun up(pointer: Long, time: Long = 0) = TouchChange(pointer, TouchAction.Up, 0x100, 0.0, 0.0, time)
    private fun touch(pointer: Long, x: Float, y: Float, pressed: Boolean = true) = RoutedPointer(pointer, x, y, pressed)
    private fun mouse(x: Float, y: Float, buttons: Int = 0) = RoutedPointer(0, x, y, buttons != 0, mouse = true, buttons = buttons)
    private fun send(type: RoutedType, vararg pointers: RoutedPointer, time: Long = 0) = Routed.Send("main", type, pointers.toList(), time)

    @Test
    fun aSwipeMovesThePointerItPressedAndReleasesItWhereItLastWas() {
        assertEquals(listOf(send(RoutedType.Press, touch(1, 100f, 300f))), router.frame(listOf(down(1, 100.0, 300.0))))
        assertEquals(listOf(send(RoutedType.Move, touch(1, 100f, 200f), time = 16)), router.frame(listOf(move(1, 100.0, 200.0, 16))))
        assertEquals(listOf(send(RoutedType.Release, touch(1, 100f, 200f, pressed = false), time = 30)), router.frame(listOf(up(1, 30))))
    }

    @Test
    fun aGestureUnderAHoveringMouseHasItLeaveFirstAndLeavesItOut() {
        assertNull(router.mouse("main", 10f, 10f, buttons = 0), "no contact down: Compose takes the mouse as it does")
        assertEquals(
            listOf(send(RoutedType.Exit, mouse(10f, 10f)), send(RoutedType.Press, touch(1, 10f, 10f))),
            router.frame(listOf(down(1, 10.0, 10.0))),
        )
        assertEquals(listOf(send(RoutedType.Press, touch(1, 10f, 10f), touch(2, 30f, 10f))), router.frame(listOf(down(2, 30.0, 10.0))))
        assertEquals(listOf(send(RoutedType.Release, touch(1, 10f, 10f, pressed = false), touch(2, 30f, 10f))), router.frame(listOf(up(1))))
        router.frame(listOf(up(2)))
        assertEquals(listOf(send(RoutedType.Press, touch(3, 10f, 10f))), router.frame(listOf(down(3, 10.0, 10.0))), "the mouse has not come back")
    }

    @Test
    fun theMouseHoveringWhileAFingerIsDownGoesNowhereAndKeepsTheFingerDown() {
        router.frame(listOf(down(1, 10.0, 10.0)))
        assertEquals(emptyList<RoutedPointer>(), router.mouse("main", 40f, 6f, buttons = 0))
        assertEquals(listOf(send(RoutedType.Move, touch(1, 10f, 60f))), router.frame(listOf(move(1, 10.0, 60.0))))
        assertEquals(listOf(send(RoutedType.Release, touch(1, 10f, 60f, pressed = false))), router.frame(listOf(up(1))))
        assertNull(router.mouse("main", 41f, 6f, buttons = 0), "the contact lifted: the mouse is Compose's again")
    }

    @Test
    fun aMouseButtonHeldDuringATouchStaysPressedInItsEventsUntilItLifts() {
        router.mouse("main", 5f, 5f, buttons = 1)
        assertEquals(listOf(send(RoutedType.Press, touch(1, 10f, 10f), mouse(5f, 5f, buttons = 1))), router.frame(listOf(down(1, 10.0, 10.0))))
        assertEquals(listOf(mouse(7f, 5f, buttons = 1), touch(1, 10f, 10f)), router.mouse("main", 7f, 5f, buttons = 1))
        assertEquals(listOf(send(RoutedType.Move, touch(1, 10f, 20f), mouse(7f, 5f, buttons = 1))), router.frame(listOf(move(1, 10.0, 20.0))))
        assertEquals(listOf(mouse(7f, 5f), touch(1, 10f, 20f)), router.mouse("main", 7f, 5f, buttons = 0), "the button lifting is sent")
        assertEquals(emptyList<RoutedPointer>(), router.mouse("main", 9f, 5f, buttons = 0), "then the mouse hovers")
        assertEquals(listOf(send(RoutedType.Move, touch(1, 10f, 30f))), router.frame(listOf(move(1, 10.0, 30.0))))
    }

    @Test
    fun aMouseButtonPressedWhileAFingerIsDownJoinsItsEvents() {
        router.mouse("main", 5f, 5f, buttons = 0)
        router.frame(listOf(down(1, 10.0, 10.0)))
        assertEquals(listOf(mouse(5f, 5f, buttons = 2), touch(1, 10f, 10f)), router.mouse("main", 5f, 5f, buttons = 2))
        assertEquals(listOf(send(RoutedType.Release, touch(1, 10f, 10f, pressed = false), mouse(5f, 5f, buttons = 2))), router.frame(listOf(up(1))))
    }

    @Test
    fun contactsOfTwoSeatsShareEveryEvent() {
        router.frame(listOf(down(1, 10.0, 10.0)))
        assertEquals(listOf(send(RoutedType.Press, touch(1, 10f, 10f), touch(2, 50f, 50f))), router.frame(listOf(down(2, 50.0, 50.0))))
        assertEquals(listOf(send(RoutedType.Move, touch(1, 10f, 10f), touch(2, 60f, 50f))), router.frame(listOf(move(2, 60.0, 50.0))))
        assertEquals(listOf(send(RoutedType.Release, touch(1, 10f, 10f, pressed = false), touch(2, 60f, 50f))), router.frame(listOf(up(1))))
        assertEquals(listOf(send(RoutedType.Move, touch(2, 70f, 50f))), router.frame(listOf(move(2, 70.0, 50.0))))
    }

    @Test
    fun aContactLiftedAndAnotherDownInOneFrameAreBothSent() {
        router.frame(listOf(down(1, 10.0, 10.0)))
        assertEquals(
            listOf(
                send(RoutedType.Press, touch(1, 10f, 10f), touch(2, 50f, 50f)),
                send(RoutedType.Release, touch(1, 10f, 10f, pressed = false), touch(2, 50f, 50f)),
            ),
            router.frame(listOf(up(1), down(2, 50.0, 50.0))),
        )
    }

    @Test
    fun aSeatsCancelEndsTheSceneAndTheOtherSeatsContactsUntilTheyLift() {
        router.frame(listOf(down(1, 10.0, 10.0)))
        router.frame(listOf(down(2, 50.0, 50.0)))
        assertEquals(listOf(Routed.Cancel("main")), router.cancel(setOf(1)))
        assertTrue(router.frame(listOf(move(2, 60.0, 50.0))).isEmpty(), "the other seat's contact was cancelled with the scene")
        assertTrue(router.frame(listOf(up(2))).isEmpty())
        assertEquals(listOf(send(RoutedType.Press, touch(3, 5f, 5f))), router.frame(listOf(down(3, 5.0, 5.0))))
    }

    @Test
    fun aContactOutlivingItsSurfaceEndsAndIsDropped() {
        router.frame(listOf(down(1, 10.0, 10.0)))
        surfaces["main"] = 0x300
        assertEquals(listOf(Routed.Cancel("main")), router.frame(listOf(move(1, 20.0, 10.0))))
        assertTrue(router.frame(listOf(up(1))).isEmpty())
    }

    @Test
    fun aTargetDroppedMidGestureEndsItsContactsAndForgetsItsMouse() {
        router.mouse("main", 5f, 5f, buttons = 1)
        router.frame(listOf(down(1, 10.0, 10.0)))
        assertEquals(listOf(Routed.Cancel("main")), router.drop("main"))
        assertTrue(router.frame(listOf(move(1, 20.0, 10.0), up(1))).isEmpty())
        assertEquals(listOf(send(RoutedType.Press, touch(2, 1f, 1f))), router.frame(listOf(down(2, 1.0, 1.0))))
    }

    @Test
    fun aContactOnNoTargetIsIgnoredToTheEnd() {
        assertTrue(router.frame(listOf(down(1, 10.0, 10.0, surface = 0x999))).isEmpty())
        assertTrue(router.frame(listOf(move(1, 20.0, 10.0))).isEmpty())
        assertTrue(router.frame(listOf(up(1))).isEmpty())
    }

    @Test
    fun eachTargetGetsOnlyItsOwnContacts() {
        assertEquals(
            listOf(
                send(RoutedType.Press, touch(1, 1f, 1f)),
                Routed.Send("other", RoutedType.Press, listOf(touch(2, 2f, 2f)), 0),
            ),
            router.frame(listOf(down(1, 1.0, 1.0), down(2, 2.0, 2.0, surface = 0x200))),
        )
    }
}
