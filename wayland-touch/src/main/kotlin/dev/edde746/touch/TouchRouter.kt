package dev.edde746.touch

/**
 * One pointer of a [Routed.Send]: its id, its place in the scene's pixels and whether it is down; for the mouse
 * ([mouse]), its [buttons] down too (the caller's bits).
 */
internal data class RoutedPointer(val pointer: Long, val x: Float, val y: Float, val pressed: Boolean, val mouse: Boolean = false, val buttons: Int = 0)

/** What a [Routed.Send] tells the scene. */
internal enum class RoutedType { Press, Move, Release, Exit }

/** What [TouchRouter] asks of a target's Compose scene. */
internal sealed interface Routed<T> {
    /** One pointer event with every pointer down on the scene: each contact, and the mouse while a button is. */
    data class Send<T>(val target: T, val type: RoutedType, val pointers: List<RoutedPointer>, val timeMillis: Long) : Routed<T>

    /** The scene's pointer input ends; the pointers it had are left alone until they lift. */
    data class Cancel<T>(val target: T) : Routed<T>
}

/**
 * Every seat's touch changes ([TouchChange]) and the mouse, per target (a Compose panel), as Compose's scene takes
 * pointers: each event carries every pointer down on the scene, since the scene takes one missing from an event as
 * lifted and a new one as pressed. The mouse is in them only while a button is down: hovering, it would share each
 * touch event, and a contact's tap on what it hovers would not be one (a tap is an event of only new downs). A gesture
 * starting under a hovering mouse makes it leave the scene first ([RoutedType.Exit]), as the compositor hides it:
 * Compose keeps a hovering mouse's change for what it hovers when it skips one of its events (a move that moved
 * nothing), and hands it on with the next event there, a touch's too. A contact belongs to the target its surface was
 * when it went down ([resolve]), and to that surface: once the target's window has another surface ([surfaceOf]:
 * hidden and shown again) or none, or the target goes ([drop]), its contacts end and the rest of their changes are
 * dropped. [place] puts a contact's surface coordinates in the target's scene pixels.
 *
 * In one frame a target gets one [RoutedType.Move] for its contacts down before it that moved, then one
 * [RoutedType.Press] for those that went down (after the mouse's [RoutedType.Exit] when they start a gesture), then one
 * [RoutedType.Release] for those lifted (lifted in it, not down).
 *
 * Not thread-safe: the AWT event thread calls it.
 */
internal class TouchRouter<T : Any>(
    private val resolve: (surface: Long) -> T?,
    private val surfaceOf: (T) -> Long,
    private val place: (target: T, x: Double, y: Double) -> Pair<Float, Float>,
) {
    private class Contact(var x: Float, var y: Float)

    private class Scene(val surface: Long) {
        val contacts = LinkedHashMap<Long, Contact>()
    }

    private val scenes = HashMap<T, Scene>()
    private val mice = HashMap<T, RoutedPointer>()
    private val bound = HashMap<Long, T>()

    /** Pointers whose changes are dropped until they lift: on no target, or whose target or surface went. */
    private val ignored = HashSet<Long>()

    /** One frame's changes of a seat. */
    fun frame(changes: List<TouchChange>): List<Routed<T>> {
        val groups = LinkedHashMap<T, MutableList<TouchChange>>()
        for (change in changes) {
            if (change.pointer in ignored) {
                if (change.action == TouchAction.Up) ignored -= change.pointer
                continue
            }
            val target = if (change.action == TouchAction.Down) resolve(change.surface) else bound[change.pointer]
            if (target == null) {
                if (change.action == TouchAction.Down) ignored += change.pointer
                continue
            }
            if (change.action == TouchAction.Down) bound[change.pointer] = target
            groups.getOrPut(target) { ArrayList() } += change
        }
        val routed = ArrayList<Routed<T>>()
        for ((target, group) in groups) {
            val surface = surfaceOf(target)
            if (scenes[target]?.surface?.let { it != surface } == true) end(target)?.let(routed::add)
            val scene = scenes.getOrPut(target) { Scene(surface) }
            val starts = scene.contacts.isEmpty()
            val added = LinkedHashSet<Long>()
            val lifted = LinkedHashSet<Long>()
            var moved = false
            for (change in group) {
                val pointer = change.pointer
                when (change.action) {
                    TouchAction.Down -> if (change.surface == scene.surface) {
                        val (x, y) = place(target, change.x, change.y)
                        scene.contacts[pointer] = Contact(x, y)
                        added += pointer
                    } else {
                        bound -= pointer
                        ignored += pointer
                    }
                    TouchAction.Move -> scene.contacts[pointer]?.let { contact ->
                        val (x, y) = place(target, change.x, change.y)
                        contact.x = x
                        contact.y = y
                        if (pointer !in added) moved = true
                    }
                    TouchAction.Up -> if (pointer in scene.contacts) lifted += pointer else ignored -= pointer
                }
            }
            val time = group.last().timeMillis
            if (moved) routed += Routed.Send(target, RoutedType.Move, snapshot(target, scene, without = added), time)
            if (added.isNotEmpty()) {
                if (starts) mice[target]?.takeUnless { it.pressed }?.let { mouse ->
                    routed += Routed.Send(target, RoutedType.Exit, listOf(mouse), time)
                    mice -= target
                }
                routed += Routed.Send(target, RoutedType.Press, snapshot(target, scene), time)
            }
            if (lifted.isNotEmpty()) {
                routed += Routed.Send(target, RoutedType.Release, snapshot(target, scene, lifted = lifted), time)
                for (pointer in lifted) {
                    scene.contacts -= pointer
                    bound -= pointer
                }
            }
            if (scene.contacts.isEmpty()) scenes -= target
        }
        return routed
    }

    /**
     * A seat's `wl_touch.cancel` of its contacts [pointers]: each target one of them was on has its input cancelled,
     * which ends its other contacts too (the scene expects only new pointers after a cancel).
     */
    fun cancel(pointers: Set<Long>): List<Routed<T>> {
        val routed = pointers.mapNotNull { bound[it] }.distinct().mapNotNull(::end)
        // A cancelled contact never lifts.
        ignored -= pointers
        return routed
    }

    /** [target] goes (its panel is no longer displayable): its contacts end, and its mouse is forgotten. */
    fun drop(target: T): List<Routed<T>> {
        mice -= target
        return listOfNotNull(end(target))
    }

    /**
     * The mouse at ([x], [y]) in [target]'s scene pixels with [buttons] down (none: 0), as an AWT mouse event of the
     * target tells.
     * While contacts are down on the target the scene takes the event from here: answers its pointers, the mouse first,
     * when a button is down or this event lifts the last one, and none (the event goes nowhere) when the mouse only
     * hovers; otherwise null, and the scene takes the event as it does without touch.
     */
    fun mouse(target: T, x: Float, y: Float, buttons: Int): List<RoutedPointer>? {
        val mouse = RoutedPointer(MOUSE, x, y, pressed = buttons != 0, mouse = true, buttons = buttons)
        val wasPressed = mice.put(target, mouse)?.pressed == true
        val scene = scenes[target] ?: return null
        if (!mouse.pressed && !wasPressed) return emptyList()
        return listOf(mouse) + scene.contacts.map { (pointer, contact) -> RoutedPointer(pointer, contact.x, contact.y, pressed = true) }
    }

    /** Ends [target]'s contacts: a [Routed.Cancel] when it had any. */
    private fun end(target: T): Routed<T>? {
        val scene = scenes.remove(target) ?: return null
        for (pointer in scene.contacts.keys) {
            bound -= pointer
            ignored += pointer
        }
        return Routed.Cancel(target)
    }

    private fun snapshot(target: T, scene: Scene, without: Set<Long> = emptySet(), lifted: Set<Long> = emptySet()): List<RoutedPointer> =
        scene.contacts.filterKeys { it !in without }
            .map { (pointer, contact) -> RoutedPointer(pointer, contact.x, contact.y, pressed = pointer !in lifted) } +
            listOfNotNull(mice[target]?.takeIf { it.pressed })

    private companion object {
        /** Compose's id for the mouse pointer. */
        const val MOUSE = 0L
    }
}
