package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.upcall
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A COM object for native code to call: IUnknown, whose QueryInterface answers for [interfaces] too, then the methods
 * of its [vtable] ([vtableOf]).
 *
 * It is reference counted, one reference being its maker's ([release]), and lives until the last goes. The 8 bytes at
 * [pointer] are never freed or used again, so a call that comes later still finds a vtable, and does nothing.
 */
internal abstract class ComObject(vtable: MemorySegment, private val interfaces: List<MemorySegment>) {
    private val references = AtomicInteger(1)

    /** The interface pointer to hand to native code. */
    val pointer: MemorySegment = Arena.global().allocate(ADDRESS).also {
        it.set(ADDRESS, 0, vtable)
        objects[it.address()] = this
    }

    /** Drops the maker's reference. */
    fun release() {
        dropReference()
    }

    private fun dropReference(): Int = references.decrementAndGet().also { if (it == 0) objects.remove(pointer.address()) }

    private fun queryInterface(riid: MemorySegment, out: MemorySegment): Int {
        if (out.address() == 0L || riid.address() == 0L) return E_POINTER
        val result = out.reinterpret(ADDRESS.byteSize())
        val iid = riid.reinterpret(16)
        if (iid.mismatch(IID_IUNKNOWN) != -1L && interfaces.none { iid.mismatch(it) == -1L }) {
            result.set(ADDRESS, 0, MemorySegment.NULL)
            return E_NOINTERFACE
        }
        references.incrementAndGet()
        result.set(ADDRESS, 0, pointer)
        return S_OK
    }

    /**
     * A method of [parameters] pointers after `this`, returning 32 bits (an HRESULT, a count): [body] gets the object
     * and all of the call's pointers, `this` first. It answers [otherwise] when the object is gone or [body] throws:
     * the failure is logged, since nothing may unwind into native code.
     */
    class Method(
        private val name: String,
        private val parameters: Int,
        private val otherwise: Int,
        private val body: (self: ComObject, args: Array<MemorySegment>) -> Int,
    ) {
        @Suppress("unused") // Called from native code through [stub].
        private fun called(args: Array<MemorySegment>): Int = upcall(DesktopLog.SystemLogger, "com", name, otherwise) {
            objects[args[0].address()]?.let { body(it, args) } ?: otherwise
        }

        /** The method as a function pointer, for the process's lifetime. */
        fun stub(): MemorySegment {
            val pointers = Array<MemorySegment>::class.java
            val target = MethodHandles.lookup()
                .findVirtual(Method::class.java, "called", MethodType.methodType(Int::class.javaPrimitiveType, pointers))
                .bindTo(this)
                .asCollector(pointers, parameters + 1)
            return Linker.nativeLinker().upcallStub(target, FunctionDescriptor.of(JAVA_INT, *Array(parameters + 1) { ADDRESS }), Arena.global())
        }
    }

    companion object {
        const val S_OK = 0
        const val E_NOTIMPL = 0x80004001.toInt()
        private const val E_NOINTERFACE = 0x80004002.toInt()
        private const val E_POINTER = 0x80004003.toInt()
        private const val E_UNEXPECTED = 0x8000FFFF.toInt()

        private val IID_IUNKNOWN = WinRt.guid("00000000-0000-0000-c000-000000000046")

        /** The live objects by the address of their [pointer]. */
        private val objects = ConcurrentHashMap<Long, ComObject>()

        /** IUnknown's vtable slots. */
        private val unknown = listOf(
            Method("QueryInterface", 2, E_UNEXPECTED) { self, args -> self.queryInterface(args[1], args[2]) },
            Method("AddRef", 0, 1) { self, _ -> self.references.incrementAndGet() },
            Method("Release", 0, 0) { self, _ -> self.dropReference() },
        ).map(Method::stub)

        /** The vtable of an interface whose own [methods], in its order, follow IUnknown's; for the process's lifetime. */
        fun vtableOf(vararg methods: Method): MemorySegment {
            val slots = unknown + methods.map(Method::stub)
            return Arena.global().allocate(ADDRESS, slots.size.toLong()).also { vtable ->
                slots.forEachIndexed { slot, stub -> vtable.setAtIndex(ADDRESS, slot.toLong(), stub) }
            }
        }
    }
}
