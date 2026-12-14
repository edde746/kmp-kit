package dev.edde746.touch

/** What a [TouchChange] does to its pointer. */
internal enum class TouchAction { Down, Move, Up }

/**
 * One contact's change in a `wl_touch` frame: Compose's id for the contact ([pointer]), the surface it went down on
 * ([surface]), its place in that surface's coordinates (an [TouchAction.Up] has none: the contact lifts where it last
 * was) and the change's time on the wall clock.
 */
internal data class TouchChange(
    val pointer: Long,
    val action: TouchAction,
    val surface: Long,
    val x: Double,
    val y: Double,
    val timeMillis: Long,
)

/**
 * One seat's `wl_touch` events, gathered into the changes of each `frame`, in the order they came. `wl_touch` reuses
 * its ids (a contact may lift and another go down with its id in one frame) and Compose's mouse is pointer 0, so each
 * contact gets a pointer of its own from [nextPointer], shared by every seat.
 *
 * `wl_touch`'s times are 32-bit milliseconds of no fixed base: a gesture (from its first contact down until the frame
 * its last one lifts in) keeps their differences, unwrapped, and is moved onto [now]'s clock (AWT's mouse events' wall
 * clock) as it starts.
 *
 * Not thread-safe: the thread dispatching the seat's queue calls it.
 */
internal class TouchFrames(private val nextPointer: () -> Long, private val now: () -> Long = System::currentTimeMillis) {
    private class Contact(val pointer: Long, val surface: Long)

    /** The contacts down, by `wl_touch` id. */
    private val contacts = HashMap<Int, Contact>()
    private val changes = ArrayList<TouchChange>()
    private var start = 0L
    private var elapsed = 0L
    private var lastTime = 0L

    /** `wl_touch.down` of [id] at ([x], [y]) on [surface] (its address; 0 for a surface already gone, then ignored). */
    fun down(time: Long, surface: Long, id: Int, x: Double, y: Double) {
        if (surface == 0L) return
        // A gesture starts with its first contact; one lifting in this frame still ends the last one in it.
        if (contacts.isEmpty() && changes.isEmpty()) {
            start = now()
            elapsed = 0
            lastTime = time
        }
        val contact = Contact(nextPointer(), surface)
        contacts[id] = contact
        changes += TouchChange(contact.pointer, TouchAction.Down, surface, x, y, clock(time))
    }

    fun motion(time: Long, id: Int, x: Double, y: Double) {
        val contact = contacts[id] ?: return
        changes += TouchChange(contact.pointer, TouchAction.Move, contact.surface, x, y, clock(time))
    }

    fun up(time: Long, id: Int) {
        val contact = contacts.remove(id) ?: return
        changes += TouchChange(contact.pointer, TouchAction.Up, contact.surface, 0.0, 0.0, clock(time))
    }

    /** `wl_touch.frame`: the changes since the last one. */
    fun frame(): List<TouchChange> = changes.toList().also { changes.clear() }

    /** `wl_touch.cancel`: the compositor took every contact; answers their pointers. */
    fun cancel(): Set<Long> {
        val pointers = contacts.values.mapTo(LinkedHashSet()) { it.pointer }
        changes.mapTo(pointers) { it.pointer }
        contacts.clear()
        changes.clear()
        return pointers
    }

    /** [time], a 32-bit `wl_touch` time, on the wall clock of the gesture's start. */
    private fun clock(time: Long): Long {
        elapsed += (time - lastTime) and 0xFFFFFFFFL
        lastTime = time
        return start + elapsed
    }
}
