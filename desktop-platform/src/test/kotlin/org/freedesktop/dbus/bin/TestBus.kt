package org.freedesktop.dbus.bin

import org.freedesktop.dbus.connections.BusAddress
import org.freedesktop.dbus.connections.transports.AbstractTransport
import org.freedesktop.dbus.connections.transports.TransportBuilder
import org.freedesktop.dbus.exceptions.AuthenticationException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A D-Bus daemon for tests on [address] (`unix:path=…`), taking clients once constructed: dbus-java's daemon on a
 * socket bound before this returns, with an accept loop of its own.
 *
 * It stands in for dbus-java 5.2.2's `EmbeddedDBusDaemon`, whose daemon reports running only once its thread runs:
 * until then its accept loop stops after one client and its reader threads stop at once, so a client that connects
 * early loses its connection (`NotConnected` from its `Hello`). Here the daemon reports running from `start()`, as the
 * upstream fix does (https://github.com/hypfvieh/dbus-java/pull/318), and the accept loop runs until [close]. It sits
 * in dbus-java's package for the package-private `DBusDaemon.addSock`, and goes once a dbus-java release with that fix
 * is pinned.
 */
internal class TestBus(address: String) : AutoCloseable {
    private val bound = CountDownLatch(1)
    private val transport = TransportBuilder.create(BusAddress.of("$address,listen=true")).configure()
        .withAutoConnect(false)
        .withAfterBindCallback { bound.countDown() }
        .back()
        .build()
    private val daemon = Daemon(transport).apply { start() }
    private val accepting = thread(name = "TestBus-accept", isDaemon = true) {
        try {
            while (daemon.isRunning()) {
                try {
                    daemon.addSock(transport.listen())
                } catch (_: AuthenticationException) {
                    // That client is refused; the next may connect.
                }
            }
        } catch (e: IOException) {
            if (daemon.isRunning()) throw e
        }
    }

    init {
        check(bound.await(10, TimeUnit.SECONDS)) { "the test bus didn't bind $address" }
    }

    override fun close() {
        daemon.close()
        accepting.join(10_000)
        daemon.join(10_000)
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
