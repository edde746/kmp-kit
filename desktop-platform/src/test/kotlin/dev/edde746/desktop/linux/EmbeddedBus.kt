package dev.edde746.desktop.linux

import org.freedesktop.dbus.bin.EmbeddedDBusDaemon
import java.util.concurrent.TimeUnit

/**
 * Starts the daemon and returns once it takes clients. dbus-java's own wait ends as the socket is bound, before the
 * daemon's thread runs; a client accepted before that thread runs ends the accept loop, and with it that client's
 * connection (`NotConnected` from its `Hello`). So this also waits for the daemon's thread.
 */
internal fun EmbeddedDBusDaemon.startForClients() {
    startInBackgroundAndWait(10_000)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!isRunning) {
        check(System.nanoTime() < deadline) { "the D-Bus daemon's thread didn't start" }
        Thread.yield()
    }
}
