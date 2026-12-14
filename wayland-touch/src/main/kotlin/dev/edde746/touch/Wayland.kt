package dev.edde746.touch

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * libwayland-client and libc's `poll` through FFM: what the touch reader needs of AWT's Wayland connection.
 *
 * Requests go through `wl_proxy_marshal_array_flags` (one downcall for every request, its arguments as a
 * `wl_argument` array), and every event through one `wl_proxy_add_dispatcher` upcall, [dispatch], which hands it to
 * [handler]. The core interfaces (`wl_registry`, `wl_seat`, `wl_touch`) are libwayland's own tables.
 */
internal object Wl {
    private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global())
    private val linker = Linker.nativeLinker()

    private val marshalArrayFlags = fn("wl_proxy_marshal_array_flags", ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS)
    private val addDispatcher = fn("wl_proxy_add_dispatcher", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    private val proxyDestroy = fn("wl_proxy_destroy", null, ADDRESS)
    private val proxyVersion = fn("wl_proxy_get_version", JAVA_INT, ADDRESS)
    private val createWrapper = fn("wl_proxy_create_wrapper", ADDRESS, ADDRESS)
    private val wrapperDestroy = fn("wl_proxy_wrapper_destroy", null, ADDRESS)
    private val setQueue = fn("wl_proxy_set_queue", null, ADDRESS, ADDRESS)
    private val createQueue = fn("wl_display_create_queue", ADDRESS, ADDRESS)
    private val prepareReadQueue = fn("wl_display_prepare_read_queue", JAVA_INT, ADDRESS, ADDRESS)
    private val readEvents = fn("wl_display_read_events", JAVA_INT, ADDRESS)
    private val cancelRead = fn("wl_display_cancel_read", null, ADDRESS)
    private val dispatchQueuePending = fn("wl_display_dispatch_queue_pending", JAVA_INT, ADDRESS, ADDRESS)
    private val flush = fn("wl_display_flush", JAVA_INT, ADDRESS)
    private val getFd = fn("wl_display_get_fd", JAVA_INT, ADDRESS)
    private val getError = fn("wl_display_get_error", JAVA_INT, ADDRESS)
    private val poll = linker.downcallHandle(
        linker.defaultLookup().findOrThrow("poll"), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
    )

    /** `WL_MARSHAL_FLAG_DESTROY`: the request is the proxy's destructor. */
    private const val DESTROY = 1
    private const val POLLIN: Short = 0x1
    private const val POLLERR = 0x8
    private const val POLLHUP = 0x10

    /** The most arguments an event read here carries (`wl_touch.down`: 6). */
    private const val MAX_ARGS = 6L

    private fun fn(name: String, result: MemoryLayout?, vararg args: MemoryLayout): MethodHandle {
        val descriptor = if (result == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(result, *args)
        return linker.downcallHandle(lib.findOrThrow(name), descriptor)
    }

    /** libwayland's table of the core interface [name] (`wl_seat`, …). */
    fun coreInterface(name: String): MemorySegment = lib.findOrThrow("${name}_interface")

    /** An event queue of [display] and a wrapper of the display whose new objects land on it. */
    fun queue(display: MemorySegment): Pair<MemorySegment, MemorySegment> {
        val queue = createQueue.invokeWithArguments(display) as MemorySegment
        val wrapper = createWrapper.invokeWithArguments(display) as MemorySegment
        check(queue.address() != 0L && wrapper.address() != 0L) { "libwayland could not make an event queue" }
        setQueue.invokeWithArguments(wrapper, queue)
        return queue to wrapper
    }

    fun destroyWrapper(wrapper: MemorySegment) {
        wrapperDestroy.invokeWithArguments(wrapper)
    }

    fun version(proxy: MemorySegment): Int = proxyVersion.invokeWithArguments(proxy) as Int

    /**
     * Sends request [opcode] of [proxy] with [args] (Int for `i`/`u`, String for `s`, null for the `new_id`
     * placeholder). With [newInterface] the request makes an object of it, at [newVersion] (the proxy's own version
     * when 0), which is returned; [destroy] makes it the proxy's destructor.
     */
    fun request(proxy: MemorySegment, opcode: Int, vararg args: Any?, newInterface: MemorySegment? = null, newVersion: Int = 0, destroy: Boolean = false): MemorySegment =
        Arena.ofConfined().use { a ->
            val array = a.allocate(8L * maxOf(1, args.size))
            args.forEachIndexed { i, value ->
                when (value) {
                    null -> array.set(ADDRESS, 8L * i, MemorySegment.NULL)
                    is Int -> array.set(JAVA_INT, 8L * i, value)
                    is String -> array.set(ADDRESS, 8L * i, a.allocateFrom(value))
                    else -> error("no wl_argument for ${value::class}")
                }
            }
            val version = if (newInterface != null && newVersion > 0) newVersion else version(proxy)
            val flags = if (destroy) DESTROY else 0
            marshalArrayFlags.invokeWithArguments(proxy, opcode, newInterface ?: MemorySegment.NULL, version, flags, array) as MemorySegment
        }

    /** Frees [proxy] without a request (an interface whose version has no destructor request). */
    fun forget(proxy: MemorySegment) {
        proxyDestroy.invokeWithArguments(proxy)
    }

    /** Routes [proxy]'s events to [handler] as its queue is dispatched. */
    fun listen(proxy: MemorySegment) {
        val rc = addDispatcher.invokeWithArguments(proxy, dispatcherStub, MemorySegment.NULL, MemorySegment.NULL) as Int
        check(rc == 0) { "wl_proxy_add_dispatcher failed" }
    }

    /** One event's arguments (`union wl_argument[]`), read by position as its signature says. */
    @JvmInline
    value class Args(private val segment: MemorySegment) {
        fun int(i: Int): Int = segment.get(JAVA_INT, 8L * i)

        fun uint(i: Int): Long = int(i).toLong() and 0xFFFFFFFFL

        /** A `wl_fixed_t` (24.8 fixed point). */
        fun fixed(i: Int): Double = int(i) / 256.0

        fun string(i: Int): String? = segment.get(ADDRESS, 8L * i).takeIf { it.address() != 0L }?.reinterpret(Long.MAX_VALUE)?.getString(0)

        /** An object argument's proxy address; 0 for null. */
        fun obj(i: Int): Long = segment.get(ADDRESS, 8L * i).address()
    }

    /** Where every event of a [listen]ed proxy goes: the proxy's address, the event's opcode and its arguments. */
    @Volatile var handler: (proxy: Long, opcode: Int, args: Args) -> Unit = { _, _, _ -> }

    /** Set when [handler] threw in an upcall, where nothing may unwind into libwayland; the reader reports it. */
    @Volatile var failure: Throwable? = null

    @JvmStatic
    @Suppress("unused") // the upcall's target
    private fun dispatch(impl: MemorySegment, proxy: MemorySegment, opcode: Int, message: MemorySegment, args: MemorySegment): Int {
        try {
            handler(proxy.address(), opcode, Args(args.reinterpret(8L * MAX_ARGS)))
        } catch (t: Throwable) {
            if (failure == null) failure = t
        }
        return 0
    }

    private val dispatcherStub: MemorySegment = linker.upcallStub(
        MethodHandles.lookup().findStatic(
            Wl::class.java, "dispatch",
            MethodType.methodType(Int::class.java, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, MemorySegment::class.java),
        ),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
        Arena.global(),
    )

    /**
     * Waits for [queue]'s events on [display], at most until some arrive, and dispatches them; false once the
     * connection is dead. libwayland's protocol for several readers of one connection (AWT's thread reads it too):
     * the queue's pending events first, then `prepare_read_queue`, `poll`, and `read_events` or `cancel_read`.
     */
    fun pump(display: MemorySegment, queue: MemorySegment): Boolean {
        while ((prepareReadQueue.invokeWithArguments(display, queue) as Int) != 0) {
            if ((dispatchQueuePending.invokeWithArguments(display, queue) as Int) < 0) return false
        }
        // A full socket (EAGAIN) is not fatal: the rest goes out on a later flush.
        if ((flush.invokeWithArguments(display) as Int) < 0 && (getError.invokeWithArguments(display) as Int) != 0) {
            cancelRead.invokeWithArguments(display)
            return false
        }
        val revents = Arena.ofConfined().use { a ->
            val fd = a.allocate(8)
            fd.set(JAVA_INT, 0, getFd.invokeWithArguments(display) as Int)
            fd.set(JAVA_SHORT, 4, POLLIN)
            if ((poll.invokeWithArguments(fd, 1, -1) as Int) < 0) 0 else fd.get(JAVA_SHORT, 6).toInt()
        }
        if (revents and POLLIN.toInt() != 0) {
            if ((readEvents.invokeWithArguments(display) as Int) < 0) return false
        } else {
            cancelRead.invokeWithArguments(display)
            if (revents and (POLLHUP or POLLERR) != 0) return false
        }
        return (dispatchQueuePending.invokeWithArguments(display, queue) as Int) >= 0
    }

    /** The connection's fatal error (an errno; EPROTO for a protocol error), 0 while it is alive. */
    fun error(display: MemorySegment): Int = getError.invokeWithArguments(display) as Int
}
