package org.freedesktop.dbus.bin

import java.nio.file.Files
import java.util.concurrent.ExecutionException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The tests' D-Bus daemon leaves nothing running behind it, however it ends. */
@OptIn(ExperimentalPathApi::class)
class TestBusTest {
    private fun threadsOf(address: String) = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.endsWith(address) }

    @Test
    fun aSocketThatCantBeBoundFailsTheBusAndLeavesNothingRunning() {
        val folder = Files.createTempDirectory("bus")
        try {
            val address = "unix:path=${folder.resolve("missing").resolve("bus")}"
            assertFailsWith<ExecutionException> { TestBus(address) }
            assertTrue(threadsOf(address).isEmpty(), "still running: ${threadsOf(address)}")
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun aClosedBusLeavesNoThreadAndNoSocket() {
        val folder = Files.createTempDirectory("bus")
        try {
            val socket = folder.resolve("bus")
            val address = "unix:path=$socket"
            TestBus(address).close()
            assertTrue(threadsOf(address).isEmpty(), "still running: ${threadsOf(address)}")
            assertFalse(socket.exists(), "the socket outlived the bus")
        } finally {
            folder.deleteRecursively()
        }
    }
}
