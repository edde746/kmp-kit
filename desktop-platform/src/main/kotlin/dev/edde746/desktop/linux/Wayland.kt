package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.bind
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
 * The compositor's global [name] ([proxy], of the interface table [type], at version 1) on the app's own connection
 * ([display], a `wl_display*`), bound through one registry on an event queue of its own (`wl_display_roundtrip_queue`,
 * read by the calling thread alone, safe beside the connection's own reader). Binding blocks for the compositor's
 * answer. [close] destroys all of it, after what the owner made from [proxy], and must come before the connection
 * closes; nothing here touches [display] after it. Not for two threads at a time: the owner holds a lock.
 * @throws IOException when the connection fails.
 */
internal class WaylandGlobal(display: Long, name: String, type: MemorySegment) : AutoCloseable {
    private val connection = MemorySegment.ofAddress(display)
    private val queue = Wayland.Api.createQueue.invokeWithArguments(connection) as MemorySegment

    /** The display's wrapper on [queue]. */
    private val wrapper = Wayland.Api.createWrapper.invokeWithArguments(connection) as MemorySegment
    private val registry: MemorySegment

    /** The global; null where the compositor has none. */
    val proxy: MemorySegment?

    init {
        check(queue.address() != 0L && wrapper.address() != 0L) { "libwayland couldn't make an event queue" }
        Wayland.Api.setQueue.invokeWithArguments(wrapper, queue)
        var id: Int? = null
        registry = Wayland.request(wrapper, 1, null, made = Wayland.Api.coreInterface("wl_registry"))
        Wayland.listen(registry) { opcode, args ->
            if (opcode == 0 && Wayland.string(args, 1) == name && id == null) id = args.get(JAVA_INT, 0)
        }
        try {
            roundtrip()
        } catch (e: IOException) {
            release()
            throw e
        }
        proxy = id?.let { Wayland.request(registry, 0, it, name, 1, null, made = type, version = 1) }
    }

    /** Sends every request and handles the events the compositor answers them with. */
    fun roundtrip() {
        if (Wayland.Api.roundtripQueue.int(connection, queue) < 0) throw IOException("the Wayland connection failed")
    }

    /** Sends the requests made so far. */
    fun flush() {
        Wayland.Api.flush.invokeWithArguments(connection)
    }

    override fun close() {
        proxy?.let(Wayland::destroy)
        release()
    }

    private fun release() {
        Wayland.forget(registry)
        Wayland.Api.wrapperDestroy.invokeWithArguments(wrapper)
        flush()
        Wayland.Api.destroyQueue.invokeWithArguments(queue)
    }
}

/**
 * libwayland-client through FFM: requests go through `wl_proxy_marshal_array_flags` and events through one
 * `wl_proxy_add_dispatcher` upcall; a protocol's interface tables are built with [message] and [fill].
 */
internal object Wayland {
    private const val TAG = "Wayland"

    /** `WL_MARSHAL_FLAG_DESTROY`: the request is the proxy's destructor. */
    private const val MARSHAL_DESTROY = 1

    /** A `union wl_argument`, a `struct wl_interface`, a `struct wl_message`. */
    private const val ARGUMENT = 8L
    const val INTERFACE = 40L
    private const val MESSAGE = 24L

    /** The most arguments an event read here carries (`wl_registry.global`: 3). */
    private const val MAX_ARGUMENTS = 3L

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

    /** Sends [proxy]'s destructor request (opcode 0 of every interface used here), which frees it. */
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
    private val handlers = ConcurrentHashMap<Long, (Int, MemorySegment) -> Unit>()

    fun listen(proxy: MemorySegment, handler: (opcode: Int, args: MemorySegment) -> Unit) {
        handlers[proxy.address()] = handler
        check(Api.addDispatcher.int(proxy, Upcall.stub, MemorySegment.NULL, MemorySegment.NULL) == 0) { "wl_proxy_add_dispatcher failed" }
    }

    // Interface tables (`struct wl_interface`: name, version, requests, events; `struct wl_message`: name, signature, the
    // types of its arguments).
    private val tables = Arena.global()

    /** An interface table to [fill]: allocated first, since tables name each other. */
    fun table(): MemorySegment = tables.allocate(INTERFACE, 8)

    class Message(val name: String, val signature: String, val types: List<MemorySegment>)

    /** A request or event: a `new_id` or object argument's type is its interface's table. */
    fun message(name: String, signature: String, vararg types: MemorySegment) = Message(name, signature, types.toList())

    fun fill(table: MemorySegment, name: String, requests: List<Message>, events: List<Message> = emptyList()) {
        table.set(ADDRESS, 0, tables.allocateFrom(name))
        table.set(JAVA_INT, 8, 1)
        table.set(JAVA_INT, 12, requests.size)
        table.set(ADDRESS, 16, messages(requests))
        table.set(JAVA_INT, 24, events.size)
        table.set(ADDRESS, 32, messages(events))
    }

    private fun messages(list: List<Message>): MemorySegment {
        if (list.isEmpty()) return MemorySegment.NULL
        val array = tables.allocate(MESSAGE * list.size, 8)
        list.forEachIndexed { i, m ->
            val types = tables.allocate(ADDRESS.byteSize() * maxOf(1, m.types.size), 8)
            m.types.forEachIndexed { j, type -> types.set(ADDRESS, ADDRESS.byteSize() * j, type) }
            array.set(ADDRESS, MESSAGE * i, tables.allocateFrom(m.name))
            array.set(ADDRESS, MESSAGE * i + 8, tables.allocateFrom(m.signature))
            array.set(ADDRESS, MESSAGE * i + 16, types)
        }
        return array
    }

    /** The dispatcher upcall: `int (*)(const void *, void *, uint32_t, const struct wl_message *, union wl_argument *)`. */
    private object Upcall {
        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun dispatch(implementation: MemorySegment, proxy: MemorySegment, opcode: Int, message: MemorySegment, args: MemorySegment): Int =
            upcall(DesktopLog.SystemLogger, TAG, "a Wayland event", 0) {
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

    /** libwayland-client's functions, bound on first use. */
    object Api {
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
