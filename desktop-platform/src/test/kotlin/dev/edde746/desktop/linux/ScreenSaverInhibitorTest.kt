package dev.edde746.desktop.linux

import org.freedesktop.dbus.bin.TestBus
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.errors.NoReply
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.types.UInt32
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The inhibition as a desktop's screen saver service sees it, over a D-Bus session bus of the test's own. */
class ScreenSaverInhibitorTest {
    private val folder = Files.createTempDirectory("bus")
    private val address = "unix:path=${folder.resolve("bus")}"
    private val daemon = TestBus(address)
    private val previousAddress = System.setProperty(SESSION_BUS, address)
    private val desktop: DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()
    private val service = Service()
    private val logged = LinkedBlockingQueue<String>()
    private val display = LinuxDisplayAwake("Example", "Playing a video") { _, _, message, _ -> logged += message }

    /** What the service was asked, in order. */
    private val calls = LinkedBlockingQueue<Call>()

    private data class Call(val name: String, val caller: String)

    private inner class Service : ScreenSaver {
        @Volatile var failing = false

        override fun Inhibit(applicationName: String, reason: String): UInt32 {
            answer("Inhibit $applicationName: $reason")
            return UInt32(7)
        }

        override fun UnInhibit(cookie: UInt32) = answer("UnInhibit $cookie")

        private fun answer(call: String) {
            // Read before the test hears of the call, which may then change it for the next.
            val fails = failing
            calls += Call(call, DBusConnection.getCallInfo().source)
            if (fails) throw NoReply("the service hangs")
        }

        override fun getObjectPath() = "/org/freedesktop/ScreenSaver"
        override fun isRemote() = false
    }

    private fun provideService() {
        desktop.exportObject(service)
        desktop.requestBusName("org.freedesktop.ScreenSaver")
    }

    private fun nextCall() = assertNotNull(calls.poll(5, TimeUnit.SECONDS), "a call within 5 s")

    /** Waits until [caller]'s connection is off the bus, which ends its inhibitions. */
    private fun assertLeaves(caller: String) {
        val bus = desktop.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (bus.NameHasOwner(caller)) {
            assertTrue(System.nanoTime() < deadline, "$caller leaves the bus within 5 s")
            Thread.sleep(20)
        }
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        display.close()
        desktop.close()
        daemon.close()
        if (previousAddress == null) System.clearProperty(SESSION_BUS) else System.setProperty(SESSION_BUS, previousAddress)
        folder.deleteRecursively()
    }

    @Test
    fun theDisplayIsHeldWhileAwakeAndARepeatChangesNothing() {
        provideService()
        display.keepAwake(false)
        display.keepAwake(true)
        display.keepAwake(true)
        display.keepAwake(false)
        display.keepAwake(false)
        display.keepAwake(true)
        val names = List(3) { nextCall() }
        assertEquals(listOf("Inhibit Example: Playing a video", "UnInhibit 7", "Inhibit Example: Playing a video"), names.map { it.name })
        assertEquals(1, names.map { it.caller }.distinct().size, "over one connection")
        display.close()
        assertLeaves(names.first().caller)
        assertNull(calls.poll())
    }

    @Test
    fun aReleaseThatFailsEndsTheConnectionAndTheNextHoldConnectsAnew() {
        provideService()
        display.keepAwake(true)
        val held = nextCall()
        service.failing = true
        display.keepAwake(false)
        assertEquals("UnInhibit 7", nextCall().name)
        assertLeaves(held.caller)

        service.failing = false
        display.keepAwake(true)
        val again = nextCall()
        assertEquals("Inhibit Example: Playing a video", again.name)
        assertNotEquals(held.caller, again.caller)
        display.keepAwake(false)
        assertEquals("UnInhibit 7", nextCall().name)
    }

    /** The service may have taken a hold whose answer never came. */
    @Test
    fun aHoldThatFailsEndsTheConnectionToo() {
        provideService()
        service.failing = true
        display.keepAwake(true)
        assertLeaves(nextCall().caller)
        display.keepAwake(true)
        service.failing = false
        display.keepAwake(false)
        display.keepAwake(true)
        nextCall()
        display.keepAwake(false)
        assertEquals("UnInhibit 7", nextCall().name)
        assertNull(calls.poll(), "a repeat of the failed hold isn't tried again")
    }

    @Test
    fun aMissingServiceIsLoggedOnceAndUsedOnceItIsThere() {
        repeat(3) {
            display.keepAwake(true)
            display.keepAwake(false)
        }
        assertNotNull(logged.poll(5, TimeUnit.SECONDS), "logged")
        provideService()
        display.keepAwake(true)
        nextCall()
        assertNull(logged.poll())
    }

    @Test
    fun aCompositorWithIdleInhibitionHoldsTheDisplayInPlaceOfTheService() {
        assumeTrue("Linux", System.getProperty("os.name").startsWith("Linux"))
        provideService()
        TestCompositor("wl_compositor", "zwp_idle_inhibit_manager_v1").use { compositor ->
            fun next() = compositor.requests.poll(5, TimeUnit.SECONDS)
            val display = LinuxDisplayAwake("Example", "Playing a video", compositor.window) { _, _, message, _ -> logged += message }
            display.keepAwake(true)
            display.keepAwake(true)
            assertEquals("inhibit for 1", next())
            display.keepAwake(false)
            assertEquals("release", next())
            display.keepAwake(true)
            assertEquals("inhibit for 1", next())
            display.close()
            assertEquals("release", next())
            assertNull(compositor.requests.poll())
        }
        assertNull(calls.poll(), "the service isn't asked too")
        assertNull(logged.poll())
    }

    @Test
    fun aCompositorWithoutIdleInhibitionLeavesItToTheService() {
        assumeTrue("Linux", System.getProperty("os.name").startsWith("Linux"))
        provideService()
        TestCompositor("wl_compositor").use { compositor ->
            LinuxDisplayAwake("Example", "Playing a video", compositor.window).use { display ->
                display.keepAwake(true)
                assertEquals("Inhibit Example: Playing a video", nextCall().name)
                display.keepAwake(false)
                assertEquals("UnInhibit 7", nextCall().name)
            }
            assertNull(compositor.requests.poll())
        }
    }

    private companion object {
        const val SESSION_BUS = "DBUS_SESSION_BUS_ADDRESS"
    }
}
