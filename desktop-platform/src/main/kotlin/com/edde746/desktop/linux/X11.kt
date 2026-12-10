package com.edde746.desktop.linux

import com.edde746.desktop.bind
import com.edde746.desktop.int
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/** The Xlib calls of [com.edde746.desktop.DesktopWindow] on X11: the Xft scale and text properties of a window. */
internal object X11 {
    private const val PROP_MODE_REPLACE = 0
    private const val ANY_PROPERTY_TYPE = 0L
    private val lib = SymbolLookup.libraryLookup("libX11.so.6", Arena.global())
    private val xOpenDisplay = lib.bind("XOpenDisplay", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val xCloseDisplay = lib.bind("XCloseDisplay", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val xResourceManagerString = lib.bind("XResourceManagerString", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val xInternAtom = lib.bind("XInternAtom", FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, JAVA_INT))
    private val xChangeProperty = lib.bind(
        "XChangeProperty", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
    )
    private val xGetWindowProperty = lib.bind(
        "XGetWindowProperty",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
    )
    private val xFree = lib.bind("XFree", FunctionDescriptor.of(JAVA_INT, ADDRESS))

    /**
     * `Xft.dpi` / 96 from the RESOURCE_MANAGER string (KDE sets 163 at 1.7×), or null when unset or no display is
     * reachable. Opens a short-lived connection of its own; no XInitThreads, which would have to precede AWT's own Xlib
     * use (libX11 ≥ 1.8 locks by default).
     */
    fun xftScale(): Double? {
        val display = xOpenDisplay.invokeWithArguments(MemorySegment.NULL) as MemorySegment
        if (display.address() == 0L) return null
        try {
            val resources = (xResourceManagerString.invokeWithArguments(display) as MemorySegment).text() ?: return null
            return xftDpi(resources)?.let { it / 96.0 }
        } finally {
            xCloseDisplay.invokeWithArguments(display)
        }
    }

    /** Sets [window]'s property [name] to the text [value] (8-bit, of the type [type]) over the connection [display]. */
    fun setText(display: Long, window: Long, name: String, type: String, value: String) {
        Arena.ofConfined().use { a ->
            val bytes = value.toByteArray()
            xChangeProperty.invokeWithArguments(
                MemorySegment.ofAddress(display), window, atom(a, display, name), atom(a, display, type), 8, PROP_MODE_REPLACE,
                a.allocateFrom(JAVA_BYTE, *bytes), bytes.size,
            )
        }
    }

    /** [window]'s property [name] as text, read over the connection [display]; null when it has none. */
    fun text(display: Long, window: Long, name: String): String? = Arena.ofConfined().use { a ->
        val type = a.allocate(JAVA_LONG)
        val format = a.allocate(JAVA_INT)
        val count = a.allocate(JAVA_LONG)
        val after = a.allocate(JAVA_LONG)
        val data = a.allocate(ADDRESS)
        val status = xGetWindowProperty.int(
            MemorySegment.ofAddress(display), window, atom(a, display, name), 0L, 1024L, 0, ANY_PROPERTY_TYPE, type, format, count, after, data,
        )
        check(status == 0) { "could not read the property $name of window $window (XGetWindowProperty: $status)" }
        val bytes = data.get(ADDRESS, 0)
        if (bytes.address() == 0L) return null
        try {
            if (type.get(JAVA_LONG, 0) == 0L) null else String(bytes.reinterpret(count.get(JAVA_LONG, 0)).toArray(JAVA_BYTE))
        } finally {
            xFree.invokeWithArguments(bytes)
        }
    }

    private fun atom(a: Arena, display: Long, name: String): Long =
        xInternAtom.invokeWithArguments(MemorySegment.ofAddress(display), a.allocateFrom(name), 0) as Long

    private fun MemorySegment.text(): String? = if (address() == 0L) null else reinterpret(Long.MAX_VALUE).getString(0)
}

/** `Xft.dpi` in an X resource string, or null when it has none. */
internal fun xftDpi(resources: String): Double? =
    Regex("""(?m)^Xft\.dpi:\s*([0-9.]+)""").find(resources)?.groupValues?.get(1)?.toDoubleOrNull()
