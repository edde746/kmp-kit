package dev.edde746.desktop.linux

import dev.edde746.desktop.DialogParent
import java.io.IOException
import java.lang.foreign.MemorySegment

/**
 * Keeps the display that shows [window] awake through the compositor (idle-inhibit-unstable-v1's
 * `zwp_idle_inhibitor_v1` on the window's surface): the only way on compositors without a screen saver service on
 * D-Bus (Sway, labwc, river, Wayfire). It counts while the window is visible.
 *
 * [close] releases everything, and must come before the window's connection closes; nothing here touches the window
 * after it.
 */
internal class WaylandIdleInhibitor(private val window: DialogParent.Wayland) : AutoCloseable {
    private val lock = Any()

    // Guarded by lock.
    private var closed = false
    private var manager: WaylandGlobal? = null
    private var inhibitor: MemorySegment? = null

    /**
     * Holds the display awake while [awake], releases it otherwise. False, with nothing held, when the compositor has no
     * idle inhibition; the first call blocks for its answer.
     * @throws IOException when the connection fails.
     */
    fun keepAwake(awake: Boolean): Boolean = synchronized(lock) {
        if (closed) return true
        val manager = manager ?: WaylandGlobal(window.display, MANAGER, Interfaces.manager).also { manager = it }
        val proxy = manager.proxy ?: return false
        val held = inhibitor
        if (awake == (held != null)) return true
        if (held == null) {
            inhibitor = Wayland.request(proxy, 1, null, MemorySegment.ofAddress(window.surface), made = Interfaces.inhibitor)
        } else {
            Wayland.destroy(held)
            inhibitor = null
        }
        manager.flush()
        true
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            inhibitor?.let(Wayland::destroy)
            manager?.close()
        }
    }

    private companion object {
        const val MANAGER = "zwp_idle_inhibit_manager_v1"
    }

    /** The interface tables of idle-inhibit-unstable-v1, exactly as the protocol's XML has them. */
    private object Interfaces {
        val manager: MemorySegment = Wayland.table()
        val inhibitor: MemorySegment = Wayland.table()

        init {
            Wayland.fill(
                manager, MANAGER,
                requests = listOf(Wayland.message("destroy", ""), Wayland.message("create_inhibitor", "no", inhibitor, Wayland.Api.coreInterface("wl_surface"))),
            )
            Wayland.fill(inhibitor, "zwp_idle_inhibitor_v1", requests = listOf(Wayland.message("destroy", "")))
        }
    }
}
