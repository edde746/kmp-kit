package dev.edde746.desktop

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets.UTF_16LE

// Binding and calling native functions through the JDK's FFM API (Win32, the Windows Runtime, libsecret).

/** The function [name] of this library as a handle; throws [NoSuchElementException] ("Symbol not found: …") without it. */
internal fun SymbolLookup.bind(name: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle =
    Linker.nativeLinker().downcallHandle(findOrThrow(name), descriptor, *options)

/** Calls this handle with [args] and returns its `int` result. */
internal fun MethodHandle.int(vararg args: Any?): Int = invokeWithArguments(*args) as Int

/**
 * `GetLastError` of a Win32 call, Windows only: a function bound with [capture] takes a segment from [allocate] as its
 * first argument, and [of] reads the call's error from it. (Calling `GetLastError` itself is too late: the JVM makes
 * Win32 calls of its own in between.)
 */
internal object LastError {
    val capture: Linker.Option = Linker.Option.captureCallState("GetLastError")
    private val STATE = Linker.Option.captureStateLayout()
    private val ERROR = STATE.byteOffset(groupElement("GetLastError"))

    fun allocate(arena: Arena): MemorySegment = arena.allocate(STATE)

    fun of(state: MemorySegment): Int = state.get(JAVA_INT, ERROR)
}

/** [text] as a NUL-terminated wide string (`LPCWSTR`). */
internal fun Arena.wide(text: String): MemorySegment = allocateFrom(text, UTF_16LE)

/** The NUL-terminated wide string (`LPWSTR`) at this pointer. */
internal fun MemorySegment.wideString(): String = reinterpret(Long.MAX_VALUE).getString(0, UTF_16LE)
