package org.freedesktop.dbus.bin

import org.freedesktop.dbus.connections.BusAddress
import org.freedesktop.dbus.connections.transports.AbstractTransport
import org.freedesktop.dbus.connections.transports.TransportBuilder
import org.freedesktop.dbus.exceptions.AuthenticationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A D-Bus daemon for tests on [address] (`unix:path=…`), taking clients once constructed: dbus-java's daemon on a
 * socket bound before this returns, with an accept loop of its own. A socket that can't be bound fails the
 * constructor, which leaves nothing running.
 *
 * It stands in for dbus-java 5.2.2's `EmbeddedDBusDaemon`, whose daemon reports running only once its thread runs:
 * until then its accept loop stops after one client and its reader threads stop at once, so a client that connects
 * early loses its connection (`NotConnected` from its `Hello`). Here the daemon reports running from `start()`, as the
 * upstream fix does (https://github.com/hypfvieh/dbus-java/pull/318), and the accept loop runs until [close]. It sits
 * in dbus-java's package for the package-private `DBusDaemon.addSock`, and goes once a dbus-java release with that fix
 * is pinned.
 */
internal class TestBus(private val address: String) : AutoCloseable {
    /** Completes as the socket is bound, or with why it couldn't be. */
    private val bound = CompletableFuture<Unit>()
    private val transport = TransportBuilder.create(BusAddress.of("$address,listen=true")).configure()
        .withAutoConnect(false)
        .withAfterBindCallback { bound.complete(Unit) }
        .back()
        .build()
    private val daemon = Daemon(transport).apply { name = "TestBus $address" }
    private val acceptor = Thread(::accept, "TestBus accept $address").apply { isDaemon = true }

    init {
        daemon.start()
        acceptor.start()
        try {
            bound.get(10, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /**
     * Accepts clients until [close], which interrupts this thread: a `listen` under way or about to start (which would
     * bind the socket again) fails at once, as the socket's `accept` is interruptible, and the transport closes as this
     * ends, so no socket outlives [close].
     */
    private fun accept() {
        try {
            while (daemon.isRunning()) {
                try {
                    daemon.addSock(transport.listen())
                } catch (_: AuthenticationException) {
                    // That client is refused; the next may connect.
                }
            }
        } catch (e: Exception) {
            // Before the bind: the constructor fails with it. After it, only close ends this loop.
            if (!bound.completeExceptionally(e) && daemon.isRunning()) throw e
        } finally {
            transport.close()
        }
    }

    /** Stops the daemon and the accept loop, and waits for both threads to end. */
    override fun close() {
        daemon.close()
        acceptor.interrupt()
        acceptor.join(10_000)
        daemon.join(10_000)
        check(!acceptor.isAlive && !daemon.isAlive) { "the test bus on $address didn't stop" }
    }

    /** Running from [start] until [close], whether or not its thread has run yet. */
    private class Daemon(transport: AbstractTransport) : DBusDaemon(transport) {
        @Volatile private var running = false

        override fun start() {
            running = true
            super.start()
        }

        override fun isRunning(): Boolean = running

        override fun close() {
            running = false
            super.close()
        }
    }
}
