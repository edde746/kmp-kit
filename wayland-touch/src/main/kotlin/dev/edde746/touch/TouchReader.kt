package dev.edde746.touch

import dev.edde746.desktop.DesktopLog
import java.lang.foreign.MemorySegment

/**
 * Reads every seat's touch on AWT's Wayland connection [display], on the calling thread, for as long as the connection
 * lives: an event queue and a `wl_registry` of its own, each `wl_seat` bound again (a client may bind a global any
 * number of times, and the compositor sends its touch to each of the client's `wl_touch` objects), and a `wl_touch`
 * while the seat has touch. Each seat's events go through its [TouchFrames], whose contacts take their pointers from
 * one counter: a frame's changes to [deliver], a cancelled seat's pointers to [cancel]. What fails is logged to [log]:
 * a seat it can't read is left out, and touch stops with a connection it can't read.
 */
internal class TouchReader(
    private val display: MemorySegment,
    private val log: DesktopLog,
    private val deliver: (List<TouchChange>) -> Unit,
    private val cancel: (Set<Long>) -> Unit,
) {
    private inner class Seat(val global: Int, val proxy: MemorySegment) {
        var touch: MemorySegment? = null
        val frames = TouchFrames(nextPointer = { nextPointer++ })
    }

    private val seats = HashMap<Long, Seat>()
    private val touches = HashMap<Long, Seat>()
    private var registry = MemorySegment.NULL

    /** Compose's id of the next contact, of any seat (the mouse is 0). */
    private var nextPointer = 1L

    fun run() {
        try {
            val (queue, wrapper) = Wl.queue(display)
            try {
                registry = Wl.request(wrapper, GET_REGISTRY, null, newInterface = Wl.coreInterface("wl_registry"), newVersion = 1)
            } finally {
                Wl.destroyWrapper(wrapper)
            }
            Wl.handler = ::event
            Wl.listen(registry)
            while (Wl.pump(display, queue)) {
                Wl.failure?.let { failure ->
                    Wl.failure = null
                    log.write(DesktopLog.Level.ERROR, TAG, "a touch event failed", failure)
                }
            }
            log.write(DesktopLog.Level.ERROR, TAG, "the Wayland connection failed (error ${Wl.error(display)}); touch stops", null)
        } catch (t: Throwable) {
            log.write(DesktopLog.Level.ERROR, TAG, "touch stops: reading it failed", t)
        }
    }

    private fun event(proxy: Long, opcode: Int, args: Wl.Args) {
        if (proxy == registry.address()) return registryEvent(opcode, args)
        seats[proxy]?.let { if (opcode == SEAT_CAPABILITIES) capabilities(it, args.uint(0)) }
        val seat = touches[proxy] ?: return
        val frames = seat.frames
        when (opcode) {
            TOUCH_DOWN -> frames.down(args.uint(1), args.obj(2), args.int(3), args.fixed(4), args.fixed(5))
            TOUCH_UP -> frames.up(args.uint(1), args.int(2))
            TOUCH_MOTION -> frames.motion(args.uint(0), args.int(1), args.fixed(2), args.fixed(3))
            TOUCH_FRAME -> frames.frame().takeIf { it.isNotEmpty() }?.let(deliver)
            TOUCH_CANCEL -> frames.cancel().takeIf { it.isNotEmpty() }?.let(cancel)
        }
    }

    private fun registryEvent(opcode: Int, args: Wl.Args) {
        when (opcode) {
            GLOBAL -> if (args.string(1) == "wl_seat") {
                val name = args.uint(0).toInt()
                val version = minOf(args.uint(2).toInt(), SEAT_VERSION)
                val proxy = try {
                    Wl.request(registry, BIND, name, "wl_seat", version, null, newInterface = Wl.coreInterface("wl_seat"), newVersion = version)
                } catch (e: IllegalStateException) {
                    log.write(DesktopLog.Level.WARN, TAG, "a seat is left without touch", e)
                    return
                }
                seats[proxy.address()] = Seat(name, proxy)
                Wl.listen(proxy)
            }
            GLOBAL_REMOVE -> {
                val seat = seats.values.firstOrNull { it.global == args.uint(0).toInt() } ?: return
                releaseTouch(seat)
                seats.remove(seat.proxy.address())
                if (Wl.version(seat.proxy) >= SEAT_RELEASE_SINCE) Wl.request(seat.proxy, SEAT_RELEASE, destroy = true) else Wl.forget(seat.proxy)
            }
        }
    }

    private fun capabilities(seat: Seat, capabilities: Long) {
        val hasTouch = capabilities and CAPABILITY_TOUCH != 0L
        if (hasTouch && seat.touch == null) {
            val touch = try {
                Wl.request(seat.proxy, GET_TOUCH, null, newInterface = Wl.coreInterface("wl_touch"))
            } catch (e: IllegalStateException) {
                log.write(DesktopLog.Level.WARN, TAG, "a seat's touch screen is left out", e)
                return
            }
            seat.touch = touch
            touches[touch.address()] = seat
            Wl.listen(touch)
        } else if (!hasTouch) {
            releaseTouch(seat)
        }
    }

    /** The seat's touch goes: what it held down is cancelled. */
    private fun releaseTouch(seat: Seat) {
        val touch = seat.touch ?: return
        seat.touch = null
        touches.remove(touch.address())
        seat.frames.cancel().takeIf { it.isNotEmpty() }?.let(cancel)
        if (Wl.version(touch) >= TOUCH_RELEASE_SINCE) Wl.request(touch, TOUCH_RELEASE, destroy = true) else Wl.forget(touch)
    }

    private companion object {
        const val TAG = "WaylandTouch"

        // wl_display, wl_registry, wl_seat and wl_touch requests and events (wayland.xml).
        const val GET_REGISTRY = 1
        const val BIND = 0
        const val GLOBAL = 0
        const val GLOBAL_REMOVE = 1
        const val SEAT_CAPABILITIES = 0
        const val GET_TOUCH = 2
        const val SEAT_RELEASE = 3
        const val SEAT_RELEASE_SINCE = 5
        const val CAPABILITY_TOUCH = 4L
        const val TOUCH_DOWN = 0
        const val TOUCH_UP = 1
        const val TOUCH_MOTION = 2
        const val TOUCH_FRAME = 3
        const val TOUCH_CANCEL = 4
        const val TOUCH_RELEASE = 0
        const val TOUCH_RELEASE_SINCE = 3

        /** wl_seat's version bound: 5 has every request used here; 6's touch shape and orientation aren't read. */
        const val SEAT_VERSION = 5
    }
}
