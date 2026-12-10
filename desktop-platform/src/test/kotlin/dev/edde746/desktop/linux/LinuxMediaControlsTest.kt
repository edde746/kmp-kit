package dev.edde746.desktop.linux

import dev.edde746.desktop.MediaCommand
import dev.edde746.desktop.MediaKind
import dev.edde746.desktop.MediaState
import dev.edde746.desktop.PlaybackStatus
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.bin.EmbeddedDBusDaemon
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.errors.InvalidMethodArgument
import org.freedesktop.dbus.errors.PropertyReadOnly
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import org.junit.Assume.assumeTrue
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** MPRIS as a desktop's media controls see it, over a D-Bus session bus of the test's own. */
class LinuxMediaControlsTest {
    private val folder = Files.createTempDirectory("bus")
    private val address = "unix:path=${folder.resolve("bus")}"
    private val daemon = EmbeddedDBusDaemon("$address,listen=true").apply { startInBackgroundAndWait(10_000) }
    private val previousAddress = System.setProperty(SESSION_BUS, address)
    private val ui = Executors.newSingleThreadExecutor { Thread(it, "app-ui") }
    private val commands = LinkedBlockingQueue<MediaCommand>()
    private val raised = LinkedBlockingQueue<String>()
    @Volatile private var artworkBytes: ByteArray? = null
    private val controls = LinuxMediaControls(
        appId = "org.example.app",
        identity = "Example",
        loader = { _, _ -> artworkBytes },
        raise = { raised += Thread.currentThread().name },
        dispatcher = ui,
        log = { level, tag, message, error -> System.err.println("$level $tag $message ${error?.stackTraceToString().orEmpty()}") },
    )
    private val client: DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        controls.close()
        client.close()
        daemon.close()
        ui.shutdownNow()
        if (previousAddress == null) System.clearProperty(SESSION_BUS) else System.setProperty(SESSION_BUS, previousAddress)
        folder.deleteRecursively()
    }

    private fun state(
        title: String = "Arrival",
        canPlayPause: Boolean = true,
        speedRange: ClosedFloatingPointRange<Double>? = null,
        trackKey: String? = null,
        artworkUrl: String? = null,
    ) = MediaState(
        title = title, subtitle = "Ambient Works", artworkUrl = artworkUrl, durationSeconds = 240.0, positionSeconds = 10.0, rate = 1.0,
        status = PlaybackStatus.PLAYING, canPlayPause = canPlayPause, canSeek = true, canSkipNext = false, canSkipPrevious = false,
        speedRange = speedRange, kind = MediaKind.MUSIC, album = "Selected Works", trackKey = trackKey,
    )

    private fun show(state: MediaState) = controls.show(state) { commands += it }

    private val player get() = client.getRemoteObject(BUS_NAME, OBJECT_PATH, MprisPlayer::class.java)
    private val properties get() = client.getRemoteObject(BUS_NAME, OBJECT_PATH, Properties::class.java)

    /** The Metadata property as a client reads it, each value unwrapped from its variant. */
    private fun metadata(): Map<*, Any?> = properties.Get<Any>(PLAYER, "Metadata").let { if (it is Variant<*>) it.value else it }
        .let { it as Map<*, *> }.mapValues { (_, value) -> if (value is Variant<*>) value.value else value }

    /** Waits until [check] holds: the controls take each state on a thread of their own. */
    private fun eventually(what: String, check: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            val result = runCatching(check)
            if (result.getOrDefault(false)) return
            assertTrue(System.nanoTime() < deadline, "$what within 10 s; last: ${result.exceptionOrNull()}")
            Thread.sleep(20)
        }
    }

    private fun showAndWait(state: MediaState) {
        show(state)
        eventually("the controls show ${state.title}") { metadata()["xesam:title"] == state.title }
    }

    private fun nextCommand(): MediaCommand? = commands.poll(5, TimeUnit.SECONDS)

    @Test
    fun theDesktopsCommandsReachThePlaybacksHandlerOnTheAppsDispatcher() {
        showAndWait(state())
        player.PlayPause()
        assertEquals(MediaCommand.TogglePause, nextCommand())
        player.Seek(5_000_000)
        assertEquals(MediaCommand.SeekBy(5.0), nextCommand())
        client.getRemoteObject(BUS_NAME, OBJECT_PATH, MprisRoot::class.java).Raise()
        assertEquals("app-ui", raised.poll(5, TimeUnit.SECONDS), "Raise runs on the app's dispatcher too")
    }

    /** The spec: Play and Pause do nothing and PlayPause fails while CanPlay and CanPause are false. */
    @Test
    fun playAndPauseDoNothingWhileTheStateCantPlayOrPause() {
        showAndWait(state(canPlayPause = false))
        player.Play()
        player.Pause()
        assertFailsWith<DBusExecutionException> { player.PlayPause() }
        assertNull(commands.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(false, properties.Get<Boolean>(PLAYER, "CanPause"))
    }

    /** The spec's Rate is writable: within the speeds the state offers, and 0 pauses; anything else fails. */
    @Test
    fun theDesktopSetsTheSpeedWithinTheStatesRange() {
        showAndWait(state(speedRange = 0.5..2.0))
        assertEquals(0.5, properties.Get<Double>(PLAYER, "MinimumRate"))
        assertEquals(2.0, properties.Get<Double>(PLAYER, "MaximumRate"))
        properties.Set(PLAYER, "Rate", 1.5)
        assertEquals(MediaCommand.SetSpeed(1.5), nextCommand())
        properties.Set(PLAYER, "Rate", 0.0)
        assertEquals(MediaCommand.Pause, nextCommand())
        assertFailsWith<InvalidMethodArgument>("outside the range") { properties.Set(PLAYER, "Rate", 3.0) }
        assertFailsWith<InvalidMethodArgument>("not a number") { properties.Set(PLAYER, "Rate", Double.NaN) }
        assertFailsWith<InvalidMethodArgument>("not finite") { properties.Set(PLAYER, "Rate", Double.POSITIVE_INFINITY) }
        assertNull(commands.poll(300, TimeUnit.MILLISECONDS), "none of those changes the speed")

        showAndWait(state(title = "Departure"))
        assertFailsWith<PropertyReadOnly>("without a range Rate is read-only") { properties.Set(PLAYER, "Rate", 1.5) }
        assertNull(commands.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aTrackShowsItsAlbumAndItsKeyTellsTracksApart() {
        showAndWait(state(trackKey = "item-1"))
        assertEquals("Selected Works", metadata()["xesam:album"])
        val first = metadata()["mpris:trackid"] as DBusPath
        showAndWait(state(title = "Arrival (Remastered)", trackKey = "item-1"))
        assertEquals(first, metadata()["mpris:trackid"], "a retitled item is the same track")
        show(state(title = "Arrival (Remastered)", trackKey = "item-2"))
        eventually("a new track id") { metadata()["mpris:trackid"] != first }
        assertNotEquals(first, metadata()["mpris:trackid"], "another item of the same title is another track")
    }

    /** An artwork that can't be cleaned up (its directory already gone) still lets close release the player. */
    @Test
    fun closeReleasesThePlayerWhenItsArtworkIsGone() {
        // The artwork file is owner-only (POSIX permissions), as MprisArtworkTest assumes too; the others here need none.
        assumeTrue("POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        artworkBytes = byteArrayOf(1, 2, 3)
        showAndWait(state(artworkUrl = "https://example.com/cover.jpg"))
        eventually("the artwork is published") { metadata()["mpris:artUrl"] != null }
        val file = Path.of(URI(metadata()["mpris:artUrl"] as String))
        Files.delete(file)
        Files.delete(file.parent)
        controls.close()
        val bus = client.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
        eventually("the player leaves the bus") { BUS_NAME !in bus.ListNames() }
    }

    private companion object {
        const val SESSION_BUS = "DBUS_SESSION_BUS_ADDRESS"
        const val BUS_NAME = "org.mpris.MediaPlayer2.org.example.app"
        const val OBJECT_PATH = "/org/mpris/MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"
    }
}
