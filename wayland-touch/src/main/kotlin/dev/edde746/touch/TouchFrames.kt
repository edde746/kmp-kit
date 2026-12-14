package dev.edde746.touch

/** What a [TouchEvent] tells Compose: pointers went down, moved, or were lifted. */
internal enum class TouchAction { Press, Move, Release }

/**
 * One pointer of a [TouchEvent]: Compose's id for it ([TouchFrames] gives each touch its own), its place in its
 * surface's coordinates, and whether it is down (false for the one a [TouchAction.Release] lifts).
 */
internal data class TouchPoint(val pointer: Long, val x: Double, val y: Double, val pressed: Boolean)

/** One event for Compose: [action] on the surface [surface], with every pointer down on it, at [timeMillis]. */
internal data class TouchEvent(val surface: Long, val action: TouchAction, val pointers: List<TouchPoint>, val timeMillis: Long)

/**
 * `wl_touch`'s events of one seat, turned into Compose's pointer events. The seat's `down`, `motion` and `up` gather
 * until its `frame`, which answers, for each surface touched, one [TouchAction.Move] for the pointers already down that
 * moved, then one [TouchAction.Press] for those that went down, then one [TouchAction.Release] for those lifted, each
 * with every pointer down on that surface (Android's and Compose's iOS shape). `wl_touch` reuses its ids, and Compose's
 * mouse is pointer 0, so each touch gets a pointer of its own, counting from 1.
 *
 * `wl_touch`'s times are milliseconds of no fixed base; a gesture keeps their differences (velocity, double tap) but
 * is moved onto [now]'s clock (AWT's mouse events' wall clock) as its first pointer goes down.
 *
 * Not thread-safe: the thread dispatching the seat's queue calls it.
 */
internal class TouchFrames(private val now: () -> Long = System::currentTimeMillis) {
    private class Touch(val pointer: Long, val surface: Long, var x: Double, var y: Double) {
        var added = false
        var moved = false
        var lifted = false
    }

    /** The seat's touches down (and those down or lifted in the frame being gathered), by `wl_touch` id. */
    private val touches = LinkedHashMap<Int, Touch>()
    private var nextPointer = 1L
    private var timeOffset = 0L
    private var frameTime = 0L

    /** `wl_touch.down` of [id] at ([x], [y]) on [surface] (its address; 0 for a surface already gone, then ignored). */
    fun down(time: Long, surface: Long, id: Int, x: Double, y: Double) {
        if (surface == 0L) return
        if (touches.isEmpty()) timeOffset = now() - time
        touches[id] = Touch(nextPointer++, surface, x, y).apply { added = true }
        frameTime = time
    }

    fun motion(time: Long, id: Int, x: Double, y: Double) {
        val touch = touches[id] ?: return
        touch.x = x
        touch.y = y
        touch.moved = true
        frameTime = time
    }

    fun up(time: Long, id: Int) {
        val touch = touches[id] ?: return
        touch.lifted = true
        frameTime = time
    }

    /** `wl_touch.frame`: the events of what gathered since the last one. */
    fun frame(): List<TouchEvent> {
        val time = frameTime + timeOffset
        val events = ArrayList<TouchEvent>()
        for (surface in touches.values.mapTo(LinkedHashSet()) { it.surface }) {
            val on = touches.values.filter { it.surface == surface }
            val down = on.filterNot { it.added }
            if (down.any { it.moved }) events += TouchEvent(surface, TouchAction.Move, down.map { it.point(pressed = true) }, time)
            if (on.any { it.added }) events += TouchEvent(surface, TouchAction.Press, on.map { it.point(pressed = true) }, time)
            if (on.any { it.lifted }) events += TouchEvent(surface, TouchAction.Release, on.map { it.point(pressed = !it.lifted) }, time)
        }
        touches.values.removeAll { it.lifted }
        for (touch in touches.values) {
            touch.added = false
            touch.moved = false
        }
        return events
    }

    /** `wl_touch.cancel`: the compositor took every touch; answers the surfaces that had any, whose input ends. */
    fun cancel(): Set<Long> {
        val surfaces = touches.values.mapTo(LinkedHashSet()) { it.surface }
        touches.clear()
        return surfaces
    }

    private fun Touch.point(pressed: Boolean) = TouchPoint(pointer, x, y, pressed)
}
