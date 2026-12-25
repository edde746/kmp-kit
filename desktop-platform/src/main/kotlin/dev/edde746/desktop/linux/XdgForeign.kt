package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.i
import java.io.IOException
import java.lang.foreign.MemorySegment

/**
 * A window's toplevel handles for other clients (xdg-foreign-unstable-v2's `zxdg_exporter_v2`), which a desktop portal
 * takes as a dialog's parent (`wayland:<handle>`), on the app's own connection ([display], a `wl_display*`).
 *
 * One per window: its first [export] binds the compositor's exporter ([WaylandGlobal]), and every later export reuses
 * it. [close] destroys all of it, and must come before the connection closes; nothing here touches [display] after it.
 * Every call holds the instance's lock while it talks to the compositor (a round trip), never while a dialog is open.
 */
internal class XdgForeign(private val display: Long, private val log: DesktopLog) : AutoCloseable {
    /** A surface's export: its [handle], until [unexport] or [close]. */
    class Export(val handle: String, val proxy: MemorySegment)

    private val lock = Any()

    // Guarded by lock.
    private var closed = false
    private var exporter: WaylandGlobal? = null
    private val exports = mutableSetOf<Export>()

    /**
     * Exports [surface] (an `xdg_toplevel`'s `wl_surface*` on [display]) until [unexport]: its handle, or null when the
     * compositor has no exporter (logged once). Blocks for the compositor's answers.
     * @throws IOException when the connection fails or the exporter was closed.
     */
    fun export(surface: Long): Export? = synchronized(lock) {
        if (closed) throw IOException("the window's dialogs were closed")
        val exporter = exporter ?: WaylandGlobal(display, EXPORTER, Interfaces.exporter).also {
            exporter = it
            if (it.proxy == null) log.i(TAG) { "the compositor has no $EXPORTER: file dialogs open on their own" }
        }
        val proxy = exporter.proxy ?: return null
        var handle: String? = null
        val exported = Wayland.request(proxy, 1, null, MemorySegment.ofAddress(surface), made = Interfaces.exported)
        Wayland.listen(exported) { opcode, args -> if (opcode == 0) handle = Wayland.string(args, 0) }
        try {
            exporter.roundtrip()
        } catch (e: IOException) {
            Wayland.destroy(exported)
            throw e
        }
        val export = Export(checkNotNull(handle) { "the compositor sent no handle for the export" }, exported)
        exports += export
        export
    }

    /** Ends [export]; nothing once [close] ended it. */
    fun unexport(export: Export) {
        synchronized(lock) {
            if (exports.remove(export)) {
                Wayland.destroy(export.proxy)
                exporter?.flush()
            }
        }
    }

    /** Destroys every export and the exporter. Before the connection closes; once. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            exports.forEach { Wayland.destroy(it.proxy) }
            exports.clear()
            exporter?.close()
        }
    }

    private companion object {
        const val TAG = "Files"
        const val EXPORTER = "zxdg_exporter_v2"
    }

    /** The interface tables of xdg-foreign-unstable-v2's exporter side, exactly as the protocol's XML has them. */
    private object Interfaces {
        val exporter: MemorySegment = Wayland.table()
        val exported: MemorySegment = Wayland.table()

        init {
            Wayland.fill(
                exporter, EXPORTER,
                requests = listOf(Wayland.message("destroy", ""), Wayland.message("export_toplevel", "no", exported, Wayland.Api.coreInterface("wl_surface"))),
            )
            Wayland.fill(
                exported, "zxdg_exported_v2",
                requests = listOf(Wayland.message("destroy", "")),
                events = listOf(Wayland.message("handle", "s", MemorySegment.NULL)),
            )
        }
    }
}
