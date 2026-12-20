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
 * A Wayland toplevel's handle for another client (xdg-foreign-unstable-v2's `zxdg_exporter_v2`), which a desktop portal
 * takes as a dialog's parent (`wayland:<handle>`), over libwayland-client through FFM on the app's own connection.
 *
 * Everything of an export lives on an event queue of its own, read by the calling thread alone
 * (`wl_display_roundtrip_queue`, safe beside the connection's own reader), so the window's events are untouched.
 * Requests go through `wl_proxy_marshal_array_flags` and events through one `wl_proxy_add_dispatcher` upcall; the two
 * xdg-foreign interfaces' tables are built here, exactly as the protocol's XML has them.
 */
internal object XdgForeign {
    private const val EXPORTER = "zxdg_exporter_v2"

    /**
     * Runs [use] with the handle of [surface] (an `xdg_toplevel`'s `wl_surface*` on the connection [display]), exported
     * for as long as [use] runs; with null when the compositor has no exporter (logged to [log]). Blocks for the
     * compositor's answers.
     * @throws IOException when the connection fails.
     */
    fun <T> withHandle(display: Long, surface: Long, log: DesktopLog, use: (String?) -> T): T {
        val connection = MemorySegment.ofAddress(display)
        val queue = Api.createQueue.invokeWithArguments(connection) as MemorySegment
        val wrapper = Api.createWrapper.invokeWithArguments(connection) as MemorySegment
        check(queue.address() != 0L && wrapper.address() != 0L) { "libwayland couldn't make an event queue" }
        var registry = MemorySegment.NULL
        var exporter = MemorySegment.NULL
        var exported = MemorySegment.NULL
        try {
            Api.setQueue.invokeWithArguments(wrapper, queue)
            var exporterName = -1
            registry = request(wrapper, 1, null, made = Api.coreInterface("wl_registry"))
            listen(registry) { opcode, args ->
                if (opcode == 0 && string(args, 1) == EXPORTER && exporterName == -1) exporterName = args.get(JAVA_INT, 0)
            }
            roundtrip(connection, queue)
            if (exporterName == -1) {
                log.i(TAG) { "the compositor has no $EXPORTER: the dialog opens on its own" }
                return use(null)
            }
            exporter = request(registry, 0, exporterName, EXPORTER, 1, null, made = Interfaces.exporter, version = 1)
            var handle: String? = null
            exported = request(exporter, 1, null, MemorySegment.ofAddress(surface), made = Interfaces.exported)
            listen(exported) { opcode, args -> if (opcode == 0) handle = string(args, 0) }
            roundtrip(connection, queue)
            return use(checkNotNull(handle) { "the compositor sent no handle for the export" })
        } finally {
            if (exported.address() != 0L) destroy(exported)
            if (exporter.address() != 0L) destroy(exporter)
            if (registry.address() != 0L) forget(registry)
            Api.wrapperDestroy.invokeWithArguments(wrapper)
            Api.flush.invokeWithArguments(connection)
            Api.destroyQueue.invokeWithArguments(queue)
        }
    }

    private fun roundtrip(display: MemorySegment, queue: MemorySegment) {
        if (Api.roundtripQueue.int(display, queue) < 0) throw IOException("the Wayland connection failed")
    }

    /**
     * Sends request [opcode] of [proxy] with [args] (Int for `i`/`u`/`n`'s version, String for `s`, a MemorySegment for
     * `o`, null for the `new_id` placeholder); one that makes an object of the interface [made], at [version] (the
     * proxy's own when 0), returns it.
     */
    private fun request(proxy: MemorySegment, opcode: Int, vararg args: Any?, made: MemorySegment? = null, version: Int = 0, destroy: Boolean = false): MemorySegment =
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
    private fun destroy(proxy: MemorySegment) {
        handlers.remove(proxy.address())
        request(proxy, 0, destroy = true)
    }

    /** Frees [proxy] without a request (`wl_registry` has none). */
    private fun forget(proxy: MemorySegment) {
        handlers.remove(proxy.address())
        Api.proxyDestroy.invokeWithArguments(proxy)
    }

    private fun string(args: MemorySegment, i: Int): String? =
        args.get(ADDRESS, ARGUMENT * i).takeIf { it.address() != 0L }?.reinterpret(Long.MAX_VALUE)?.getString(0)

    /** Each listened proxy's events, by its address: the opcode and the `wl_argument` array. */
    private val handlers = ConcurrentHashMap<Long, (Int, MemorySegment) -> Unit>()

    private fun listen(proxy: MemorySegment, handler: (opcode: Int, args: MemorySegment) -> Unit) {
        handlers[proxy.address()] = handler
        check(Api.addDispatcher.int(proxy, dispatcher, MemorySegment.NULL, MemorySegment.NULL) == 0) { "wl_proxy_add_dispatcher failed" }
    }

    /** `int (*)(const void *, void *, uint32_t, const struct wl_message *, union wl_argument *)`; nothing leaves it. */
    @JvmStatic
    @Suppress("unused") // the upcall's target
    private fun dispatch(implementation: MemorySegment, proxy: MemorySegment, opcode: Int, message: MemorySegment, args: MemorySegment): Int =
        upcall(DesktopLog.SystemLogger, TAG, "an xdg-foreign event", 0) {
            handlers[proxy.address()]?.invoke(opcode, args.reinterpret(ARGUMENT * MAX_ARGUMENTS))
            0
        }

    private val dispatcher: MemorySegment = Linker.nativeLinker().upcallStub(
        MethodHandles.lookup().findStatic(
            XdgForeign::class.java, "dispatch",
            MethodType.methodType(Int::class.java, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, MemorySegment::class.java),
        ),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
        Arena.global(),
    )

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

    private const val TAG = "Files"

    /** `WL_MARSHAL_FLAG_DESTROY`: the request is the proxy's destructor. */
    private const val MARSHAL_DESTROY = 1

    /** A `union wl_argument`, a `struct wl_interface`, a `struct wl_message`. */
    private const val ARGUMENT = 8L
    private const val INTERFACE = 40L
    private const val MESSAGE = 24L

    /** The most arguments an event read here carries (`wl_registry.global`: 3). */
    private const val MAX_ARGUMENTS = 3L
}
