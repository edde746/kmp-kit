package dev.edde746.desktop.linux

import dev.edde746.desktop.DialogParent
import dev.edde746.desktop.bind
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * A Wayland compositor on a socket of its own that offers [globals], and a connection of libwayland's to it. It knows
 * the requests [WaylandIdleInhibitor] sends; the idle inhibitions made and ended are in [requests].
 */
internal class TestCompositor(private vararg val globals: String) : AutoCloseable {
    val requests = LinkedBlockingQueue<String>()

    private val folder = Files.createTempDirectory("wl")
    private val socket = folder.resolve("wayland")
    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))

    init {
        thread(isDaemon = true, name = "compositor") {
            try {
                server.accept().use(::serve)
            } catch (_: IOException) {
                // The client disconnected.
            }
        }
    }

    private val display = Arena.ofConfined().use { a ->
        LIB.bind("wl_display_connect", FunctionDescriptor.of(ADDRESS, ADDRESS)).invokeWithArguments(a.allocateFrom(socket.toString())) as MemorySegment
    }

    /** The connection, its `wl_display` (object 1) standing in for a surface: libwayland sends only the object's id. */
    val window = DialogParent.Wayland(display.address(), display.address())

    @OptIn(ExperimentalPathApi::class)
    override fun close() {
        LIB.bind("wl_display_disconnect", FunctionDescriptor.ofVoid(ADDRESS)).invokeWithArguments(display)
        server.close()
        folder.deleteRecursively()
    }

    private fun serve(client: SocketChannel) {
        val interfaces = mutableMapOf(1 to "wl_display")
        while (true) {
            val header = client.read(8) ?: return
            val target = header.getInt()
            val sizeAndOpcode = header.getInt()
            val body = client.read((sizeAndOpcode ushr 16) - 8) ?: return
            when (val request = "${interfaces[target]}.${sizeAndOpcode and 0xffff}") {
                "wl_display.0" -> { // sync
                    val callback = body.getInt()
                    client.send(callback, 0) { putInt(0) }
                    client.send(1, 1) { putInt(callback) }
                }
                "wl_display.1" -> { // get_registry
                    val registry = body.getInt()
                    interfaces[registry] = "wl_registry"
                    globals.forEachIndexed { name, type ->
                        client.send(registry, 0) {
                            putInt(name)
                            val text = type.toByteArray() + 0
                            putInt(text.size).put(text)
                            while (position() % 4 != 0) put(0)
                            putInt(1)
                        }
                    }
                }
                "wl_registry.0" -> { // bind: the global's name, its interface and version, the new object
                    val type = globals[body.getInt()]
                    interfaces[body.getInt(body.limit() - 4)] = type
                }
                "zwp_idle_inhibit_manager_v1.0" -> Unit
                "zwp_idle_inhibit_manager_v1.1" -> {
                    interfaces[body.getInt()] = "zwp_idle_inhibitor_v1"
                    requests += "inhibit for ${body.getInt()}"
                }
                "zwp_idle_inhibitor_v1.0" -> requests += "release"
                else -> requests += "unexpected $request"
            }
        }
    }

    private fun SocketChannel.read(size: Int): ByteBuffer? {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
        while (buffer.hasRemaining()) if (read(buffer) < 0) return null
        return buffer.flip()
    }

    private fun SocketChannel.send(target: Int, opcode: Int, arguments: ByteBuffer.() -> Unit) {
        val buffer = ByteBuffer.allocate(256).order(ByteOrder.nativeOrder()).position(8)
        buffer.arguments()
        buffer.putInt(0, target).putInt(4, (buffer.position() shl 16) or opcode).flip()
        while (buffer.hasRemaining()) write(buffer)
    }

    private companion object {
        val LIB: SymbolLookup by lazy { SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global()) }
    }
}
