package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.bind
import dev.edde746.desktop.i
import dev.edde746.desktop.int
import dev.edde746.desktop.upcall
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap

/**
 * A window's toplevel handles for other clients (xdg-foreign-unstable-v2's `zxdg_exporter_v2`), which a desktop portal
 * takes as a dialog's parent (`wayland:<handle>`), over libwayland-client through FFM on the app's own connection
 * ([display], a `wl_display*`).
 *
 * One per window: its first [export] binds the compositor's exporter, through one registry, on an event queue of its
 * own (`wl_display_roundtrip_queue`, read by the exporting thread alone, safe beside the connection's own reader), and
 * every later export reuses them. [close] destroys all of it, and must come before the connection closes; nothing here
 * touches [display] after it. Every call holds the instance's lock while it talks to the compositor (a round trip),
 * never while a dialog is open. Requests go through `wl_proxy_marshal_array_flags` and events through one
 * `wl_proxy_add_dispatcher` upcall; the two xdg-foreign interfaces' tables are built here, exactly as the protocol's
 * XML has them.
 */
internal class XdgForeign(private val display: Long, private val log: DesktopLog) : AutoCloseable {
    /** A surface's export: its [handle], until [unexport] or [close]. */
    class Export(val handle: String, val proxy: MemorySegment)

    private val lock = Any()

    // Guarded by lock.
    private var closed = false
    private var bound: Bound? = null
    private val exports = mutableSetOf<Export>()

    /** The queue, the display's wrapper on it, the registry and the exporter (NULL where the compositor has none). */
    private class Bound(val queue: MemorySegment, val wrapper: MemorySegment, val registry: MemorySegment, val exporter: MemorySegment)

    /**
     * Exports [surface] (an `xdg_toplevel`'s `wl_surface*` on [display]) until [unexport]: its handle, or null when the
     * compositor has no exporter (logged once). Blocks for the compositor's answers.
     * @throws IOException when the connection fails or the exporter was closed.
     */
    fun export(surface: Long): Export? = synchronized(lock) {
        if (closed) throw IOException("the window's dialogs were closed")
        val bound = bound ?: bind().also { bound = it }
        if (bound.exporter.address() == 0L) return null
        var handle: String? = null
        val exported = request(bound.exporter, 1, null, MemorySegment.ofAddress(surface), made = Interfaces.exported)
        listen(exported) { opcode, args -> if (opcode == 0) handle = string(args, 0) }
        try {
            roundtrip(bound.queue)
        } catch (e: IOException) {
            destroy(exported)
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
                destroy(export.proxy)
                Api.flush.invokeWithArguments(MemorySegment.ofAddress(display))
            }
        }
    }

    /** Destroys every export, the exporter, the registry and the queue. Before the connection closes; once. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            exports.forEach { destroy(it.proxy) }
            exports.clear()
            val bound = bound ?: return
            if (bound.exporter.address() != 0L) destroy(bound.exporter)
            forget(bound.registry)
            Api.wrapperDestroy.invokeWithArguments(bound.wrapper)
            Api.flush.invokeWithArguments(MemorySegment.ofAddress(display))
            Api.destroyQueue.invokeWithArguments(bound.queue)
        }
    }

    /** The queue, its wrapper and the registry, and the exporter bound when the compositor lists one. Under [lock]. */
    private fun bind(): Bound {
        val connection = MemorySegment.ofAddress(display)
        val queue = Api.createQueue.invokeWithArguments(connection) as MemorySegment
        val wrapper = Api.createWrapper.invokeWithArguments(connection) as MemorySegment
        check(queue.address() != 0L && wrapper.address() != 0L) { "libwayland couldn't make an event queue" }
        Api.setQueue.invokeWithArguments(wrapper, queue)
        var name = -1
        val registry = request(wrapper, 1, null, made = Api.coreInterface("wl_registry"))
        listen(registry) { opcode, args ->
            if (opcode == 0 && string(args, 1) == EXPORTER && name == -1) name = args.get(JAVA_INT, 0)
        }
        try {
            roundtrip(queue)
        } catch (e: IOException) {
            forget(registry)
            Api.wrapperDestroy.invokeWithArguments(wrapper)
            Api.destroyQueue.invokeWithArguments(queue)
            throw e
        }
        if (name == -1) log.i(TAG) { "the compositor has no $EXPORTER: file dialogs open on their own" }
        val exporter = if (name == -1) MemorySegment.NULL else request(registry, 0, name, EXPORTER, 1, null, made = Interfaces.exporter, version = 1)
        return Bound(queue, wrapper, registry, exporter)
    }

    private fun roundtrip(queue: MemorySegment) {
        if (Api.roundtripQueue.int(MemorySegment.ofAddress(display), queue) < 0) throw IOException("the Wayland connection failed")
    }

    private companion object {
        const val TAG = "Files"
        const val EXPORTER = "zxdg_exporter_v2"

        /** `WL_MARSHAL_FLAG_DESTROY`: the request is the proxy's destructor. */
        const val MARSHAL_DESTROY = 1

        /** A `union wl_argument`, a `struct wl_interface`, a `struct wl_message`. */
        const val ARGUMENT = 8L
        const val INTERFACE = 40L
        const val MESSAGE = 24L

        /** The most arguments an event read here carries (`wl_registry.global`: 3). */
        const val MAX_ARGUMENTS = 3L

        /**
         * Sends request [opcode] of [proxy] with [args] (Int for `i`/`u`, String for `s`, a MemorySegment for `o`, null
         * for the `new_id` placeholder); one that makes an object of the interface [made], at [version] (the proxy's
         * own when 0), returns it.
         */
        fun request(proxy: MemorySegment, opcode: Int, vararg args: Any?, made: MemorySegment? = null, version: Int = 0, destroy: Boolean = false): MemorySegment =
            Arena.ofConfined().use { a ->
                val array = a.allocate(ARGUMENT * maxOf(1, args.size))
                args.forEachIndexed { i, value ->
                    when (value) {
                        null -> array.set(ADDRESS, ARGUMENT * i, MemorySegment.NULL)
                        is Int -> array.set(JAVA_INT, ARGUMENT * i, value)
                        is String -> array.set(ADDRESS, ARGUMENT * i, a.allocateFrom(value))
                        is MemorySegment -> array.set(ADDRESS, ARGUMENT * i, value)
                        else -> error("no wl_argument for ${value::class}")
                    }
                }
                val at = if (version > 0) version else Api.proxyVersion.int(proxy)
                val result = Api.marshal.invokeWithArguments(proxy, opcode, made ?: MemorySegment.NULL, at, if (destroy) MARSHAL_DESTROY else 0, array) as MemorySegment
                check(made == null || result.address() != 0L) { "libwayland couldn't make the object of request $opcode" }
                result
            }

        /** Sends [proxy]'s destructor request (opcode 0 of both xdg-foreign interfaces), which frees it. */
        fun destroy(proxy: MemorySegment) {
            handlers.remove(proxy.address())
            request(proxy, 0, destroy = true)
        }

        /** Frees [proxy] without a request (`wl_registry` has none). */
        fun forget(proxy: MemorySegment) {
            handlers.remove(proxy.address())
            Api.proxyDestroy.invokeWithArguments(proxy)
        }

        fun string(args: MemorySegment, i: Int): String? =
            args.get(ADDRESS, ARGUMENT * i).takeIf { it.address() != 0L }?.reinterpret(Long.MAX_VALUE)?.getString(0)

        /** Each listened proxy's events, by its address: the opcode and the `wl_argument` array. */
        val handlers = ConcurrentHashMap<Long, (Int, MemorySegment) -> Unit>()

        fun listen(proxy: MemorySegment, handler: (opcode: Int, args: MemorySegment) -> Unit) {
            handlers[proxy.address()] = handler
            check(Api.addDispatcher.int(proxy, Upcall.stub, MemorySegment.NULL, MemorySegment.NULL) == 0) { "wl_proxy_add_dispatcher failed" }
        }
    }

    /** The dispatcher upcall: `int (*)(const void *, void *, uint32_t, const struct wl_message *, union wl_argument *)`. */
    private object Upcall {
        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun dispatch(implementation: MemorySegment, proxy: MemorySegment, opcode: Int, message: MemorySegment, args: MemorySegment): Int =
            upcall(DesktopLog.SystemLogger, TAG, "an xdg-foreign event", 0) {
                handlers[proxy.address()]?.invoke(opcode, args.reinterpret(ARGUMENT * MAX_ARGUMENTS))
                0
            }

        val stub: MemorySegment = Linker.nativeLinker().upcallStub(
            MethodHandles.lookup().findStatic(
                Upcall::class.java, "dispatch",
                MethodType.methodType(Int::class.java, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, MemorySegment::class.java),
            ),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
            Arena.global(),
        )
    }

    /**
     * The interface tables of xdg-foreign-unstable-v2's exporter side (`struct wl_interface`: name, version, requests,
     * events; `struct wl_message`: name, signature, the types of its arguments).
     */
    private object Interfaces {
        private val a = Arena.global()
        val exporter: MemorySegment = a.allocate(INTERFACE, 8)
        val exported: MemorySegment = a.allocate(INTERFACE, 8)

        init {
            fill(exporter, EXPORTER, requests = listOf(message("destroy", ""), message("export_toplevel", "no", exported, Api.coreInterface("wl_surface"))))
            fill(exported, "zxdg_exported_v2", requests = listOf(message("destroy", "")), events = listOf(message("handle", "s", MemorySegment.NULL)))
        }

        private class Message(val name: String, val signature: String, val types: List<MemorySegment>)

        private fun message(name: String, signature: String, vararg types: MemorySegment) = Message(name, signature, types.toList())

        private fun fill(table: MemorySegment, name: String, requests: List<Message>, events: List<Message> = emptyList()) {
            table.set(ADDRESS, 0, a.allocateFrom(name))
            table.set(JAVA_INT, 8, 1)
            table.set(JAVA_INT, 12, requests.size)
            table.set(ADDRESS, 16, messages(requests))
            table.set(JAVA_INT, 24, events.size)
            table.set(ADDRESS, 32, messages(events))
        }

        private fun messages(list: List<Message>): MemorySegment {
            if (list.isEmpty()) return MemorySegment.NULL
            val array = a.allocate(MESSAGE * list.size, 8)
            list.forEachIndexed { i, m ->
                val types = a.allocate(ADDRESS.byteSize() * maxOf(1, m.types.size), 8)
                m.types.forEachIndexed { j, type -> types.set(ADDRESS, ADDRESS.byteSize() * j, type) }
                array.set(ADDRESS, MESSAGE * i, a.allocateFrom(m.name))
                array.set(ADDRESS, MESSAGE * i + 8, a.allocateFrom(m.signature))
                array.set(ADDRESS, MESSAGE * i + 16, types)
            }
            return array
        }
    }

    /** libwayland-client's functions, bound on first use. */
    private object Api {
        private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global())

        fun coreInterface(name: String): MemorySegment = lib.findOrThrow("${name}_interface")

        val createQueue: MethodHandle = lib.bind("wl_display_create_queue", FunctionDescriptor.of(ADDRESS, ADDRESS))
        val destroyQueue: MethodHandle = lib.bind("wl_event_queue_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val createWrapper: MethodHandle = lib.bind("wl_proxy_create_wrapper", FunctionDescriptor.of(ADDRESS, ADDRESS))
        val wrapperDestroy: MethodHandle = lib.bind("wl_proxy_wrapper_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val setQueue: MethodHandle = lib.bind("wl_proxy_set_queue", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        val proxyVersion: MethodHandle = lib.bind("wl_proxy_get_version", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        val proxyDestroy: MethodHandle = lib.bind("wl_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val addDispatcher: MethodHandle = lib.bind("wl_proxy_add_dispatcher", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        val marshal: MethodHandle = lib.bind(
            "wl_proxy_marshal_array_flags", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
        )
        val roundtripQueue: MethodHandle = lib.bind("wl_display_roundtrip_queue", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        val flush: MethodHandle = lib.bind("wl_display_flush", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    }
}
