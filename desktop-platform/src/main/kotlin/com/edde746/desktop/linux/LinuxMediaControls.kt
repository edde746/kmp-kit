package com.edde746.desktop.linux

import com.edde746.desktop.ArtworkLoader
import com.edde746.desktop.DesktopLog
import com.edde746.desktop.MediaCommand
import com.edde746.desktop.MediaCommands
import com.edde746.desktop.MediaSession
import com.edde746.desktop.MediaState
import com.edde746.desktop.PlaybackStatus
import com.edde746.desktop.loadBounded
import com.edde746.desktop.offer
import com.edde746.desktop.w
import com.edde746.desktop.worker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.TypeRef
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusProperty
import org.freedesktop.dbus.annotations.DBusProperty.Access
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.errors.InvalidMethodArgument
import org.freedesktop.dbus.errors.NotSupported
import org.freedesktop.dbus.errors.PropertyReadOnly
import org.freedesktop.dbus.errors.UnknownInterface
import org.freedesktop.dbus.errors.UnknownProperty
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.Variant
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * MPRIS ([MediaSession] on Linux): while a playback shows, the app is `org.mpris.MediaPlayer2.<appId>` on the D-Bus
 * session bus, so the desktop's media controls (KDE's and GNOME's applets, the lock screen, media keys through the
 * desktop, `playerctl`) show what plays and control it. The name is under the app id, as a Flatpak's sandbox lets the
 * app own it (`org.mpris.MediaPlayer2.<app id>` and the names below it) without asking for more.
 *
 * The object `/org/mpris/MediaPlayer2` has the root interface (Identity, Raise; no Quit, no track list) and the Player
 * interface: PlaybackStatus, Metadata (track id, length, title, the subtitle as artist, a track's album, the artwork),
 * Position (extrapolated from the last [MediaState] at its rate while playing, as the spec asks), Rate, MinimumRate,
 * MaximumRate, CanGoNext, CanGoPrevious, CanPlay and CanPause ([MediaState.canPlayPause]), CanSeek; the methods Play,
 * Pause, PlayPause, Stop, Next, Previous, Seek and SetPosition. Rate is writable, as the spec has it: while the state
 * has a [MediaState.speedRange] a write sets the speed ([MediaCommand.SetSpeed]) within it and 0 pauses, as the spec
 * asks; without one a write changes nothing. The others are read-only (a write of Volume fails). As the spec asks, Play
 * and Pause do nothing and PlayPause fails while the state can't play or pause, and Next, Previous, Seek and
 * SetPosition do nothing while it doesn't offer them. Changes go out as PropertiesChanged, and a jump in position (a
 * seek) as Seeked. The name is released when the playback ends ([hide]), so no player lingers on the bus. A second
 * instance on the same bus takes `org.mpris.MediaPlayer2.<appId>.instance<pid>`, as the spec suggests.
 *
 * Through dbus-java (MIT) over the bus's Unix socket; it needs dbus-java at run time (the `linux` feature variant), and
 * the constructor throws [IllegalStateException] naming what is missing without it. Every bus call runs on one thread;
 * commands and Raise ([raise]) run through [dispatcher] ([MediaSession]'s contract). Without a session bus, or with
 * one that refuses both names, the controls stay off for the process, logged once to [log].
 *
 * The artwork URL is never published (see [MediaSession]): its bytes come from the app's [loader] and are published
 * as a private file, so the artwork appears once it has loaded.
 *
 * @param appId the app's id, which its desktop entry is named after (`<appId>.desktop`): the bus name's last part.
 * @param identity the app's name, which the controls show.
 */
public class LinuxMediaControls(
    private val appId: String,
    private val identity: String,
    private val loader: ArtworkLoader,
    private val raise: () -> Unit,
    dispatcher: Executor = MediaSession.onEventThread,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : MediaSession {
    init {
        requireDBusJava("LinuxMediaControls")
    }

    private val busName = "org.mpris.MediaPlayer2.$appId"
    private val trackPath = "/" + appId.split('.').joinToString("/") { it.replace(Regex("[^A-Za-z0-9_]"), "_") } + "/track"
    private val thread = worker("mpris")
    private val fetches = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = MediaCommands(dispatcher, log, TAG)

    // The mpris thread's state.
    private var connection: DBusConnection? = null
    private var ownedName: String? = null
    private var failed = false
    private var track = 0
    private val artwork = MprisArtwork(MprisArtwork.runtimeDirectory(System.getenv()), Path.of(System.getProperty("java.io.tmpdir")), appId)
    private var artworkFetch: Job? = null

    /** The artwork URL [artUri] is (or will be, once loaded) the file of; the mpris thread's. */
    private var artworkSource: String? = null

    /** The `file://` URI of the artwork's private file, once loaded; read by the bus's threads. */
    @Volatile private var artUri: String? = null

    /** What the controls show, read by the bus's threads. */
    @Volatile private var shown: Shown? = null

    private class Shown(val state: MediaState, val trackId: DBusPath, val atNanos: Long) {
        /** The position now: [MediaState.positionSeconds] advanced at its rate while it plays. */
        fun positionMicros(): Long {
            val np = state
            val elapsed = if (np.status == PlaybackStatus.PLAYING) (System.nanoTime() - atNanos) / 1e9 * np.rate else 0.0
            val position = np.positionSeconds + elapsed
            val capped = if (np.durationSeconds > 0) position.coerceAtMost(np.durationSeconds) else position
            return (capped.coerceAtLeast(0.0) * 1e6).roundToLong()
        }
    }

    override fun show(state: MediaState, onCommand: (MediaCommand) -> Unit) {
        commands.attach(onCommand)
        val at = System.nanoTime()
        post {
            val previous = shown
            val sameTrack = previous != null && previous.state.sameTrack(state)
            val trackId = if (sameTrack) previous.trackId else DBusPath("$trackPath/${++track}")
            val next = Shown(state, trackId, at)
            shown = next
            loadArtwork(state.artworkUrl)
            val bus = connection ?: connect() ?: return@post
            if (ownedName == null) {
                bus.exportObject(OBJECT_PATH, Exported())
                ownedName = requestName(bus)
                return@post // a new player: clients read everything
            }
            val changed = playerProperties(next).filter { (name, value) -> previous == null || playerProperties(previous)[name] != value }
            if (changed.isNotEmpty()) bus.sendMessage(Properties.PropertiesChanged(OBJECT_PATH, PLAYER, changed, emptyList()))
            // A seek, or a stall the controls should hear of: they extrapolate the position themselves otherwise.
            if (previous != null && sameTrack && abs(state.positionSeconds * 1e6 - previous.positionMicros()) > DRIFT_MICROS) {
                bus.sendMessage(MprisPlayer.Seeked(OBJECT_PATH, next.positionMicros()))
            }
        }
    }

    override fun hide() {
        commands.detach()
        post {
            shown = null
            loadArtwork(null)
            val bus = connection ?: return@post
            ownedName?.let { name ->
                try {
                    bus.releaseBusName(name)
                } catch (e: DBusException) {
                    log.w(TAG, e) { "the session bus didn't release $name" }
                }
            }
            ownedName = null
            bus.unExportObject(OBJECT_PATH)
        }
    }

    override fun close() {
        commands.detach()
        fetches.cancel()
        val queued = thread.offer {
            artwork.clear()
            try {
                connection?.close()
            } catch (e: Exception) {
                log.w(TAG, e) { "MPRIS connection close failed" }
            }
            connection = null
        }
        if (!queued) return
        thread.shutdown()
        thread.awaitTermination(3, TimeUnit.SECONDS)
    }

    /** Runs [block] on the mpris thread unless the bus turned out to be unavailable; failures are logged, not thrown. */
    private fun post(block: () -> Unit) {
        thread.offer {
            if (failed) return@offer
            try {
                block()
            } catch (e: Exception) {
                log.w(TAG, e) { "MPRIS update failed" }
            }
        }
    }

    /**
     * Fetches [url]'s bytes off this thread into the private artwork file, then publishes the metadata with it; null
     * takes the artwork away. A newer artwork, or the end of the playback, drops a fetch still under way. On the mpris
     * thread.
     */
    private fun loadArtwork(url: String?) {
        if (url == artworkSource) return
        artworkSource = url
        artworkFetch?.cancel()
        artUri = null
        artwork.clear()
        if (url == null) return
        artworkFetch = fetches.launch {
            val bytes = loader.loadBounded(url, log, TAG) ?: return@launch
            post {
                if (artworkSource != url) return@post
                artUri = artwork.write(bytes)
                val bus = connection ?: return@post
                if (ownedName != null) bus.sendMessage(Properties.PropertiesChanged(OBJECT_PATH, PLAYER, mapOf("Metadata" to Variant(metadata(shown), "a{sv}")), emptyList()))
            }
        }
    }

    private fun connect(): DBusConnection? = try {
        DBusConnectionBuilder.forSessionBus().withShared(false).build().also { connection = it }
    } catch (e: DBusException) {
        failed = true
        log.w(TAG, e) { "no D-Bus session bus: media controls unavailable" }
        null
    }

    /**
     * Owns [busName], else (another instance has it) its `.instance<pid>` name. When the bus refuses both, the object
     * goes again and the controls stay off: null, logged once.
     */
    private fun requestName(bus: DBusConnection): String? {
        val instance = "$busName.instance${ProcessHandle.current().pid()}"
        return try {
            bus.requestBusName(busName)
            busName
        } catch (_: DBusException) {
            try {
                bus.requestBusName(instance)
                instance
            } catch (e: DBusException) {
                bus.unExportObject(OBJECT_PATH)
                failed = true
                log.w(TAG) { "the session bus gave neither $busName nor $instance (${e.message}): media controls unavailable" }
                null
            }
        }
    }

    private fun rootProperties(): Map<String, Variant<*>> = linkedMapOf(
        "CanQuit" to Variant(false),
        "CanRaise" to Variant(true),
        "HasTrackList" to Variant(false),
        "Identity" to Variant(identity),
        "DesktopEntry" to Variant(appId),
        "SupportedUriSchemes" to Variant(emptyList<String>(), "as"),
        "SupportedMimeTypes" to Variant(emptyList<String>(), "as"),
    )

    /** The Player interface's properties for [s]; without a playback, a stopped player. */
    private fun playerProperties(s: Shown?, withPosition: Boolean = false): Map<String, Variant<*>> {
        val np = s?.state
        val rate = np?.rate ?: 1.0
        // The spec: MinimumRate is 1.0 or less, MaximumRate 1.0 or more, and Rate between them.
        val speeds = np?.speedRange
        return linkedMapOf(
            "PlaybackStatus" to Variant(
                when {
                    np == null || np.status == PlaybackStatus.STOPPED -> "Stopped"
                    np.playing -> "Playing"
                    else -> "Paused"
                },
            ),
            "Rate" to Variant(rate),
            "MinimumRate" to Variant(minOf(1.0, rate, speeds?.start ?: 1.0)),
            "MaximumRate" to Variant(maxOf(1.0, rate, speeds?.endInclusive ?: 1.0)),
            "Metadata" to Variant(metadata(s), "a{sv}"),
            "Volume" to Variant(1.0),
            "CanGoNext" to Variant(np?.canSkipNext == true),
            "CanGoPrevious" to Variant(np?.canSkipPrevious == true),
            "CanPlay" to Variant(np?.canPlayPause == true),
            "CanPause" to Variant(np?.canPlayPause == true),
            "CanSeek" to Variant(np?.canSeek == true),
            "CanControl" to Variant(true),
        ).apply { if (withPosition) put("Position", Variant(s?.positionMicros() ?: 0L)) }
    }

    /** The metadata of [s]: never its artwork URL, only [artUri], the artwork's private `file://` copy, once loaded. */
    private fun metadata(s: Shown?): Map<String, Variant<*>> {
        val np = s?.state ?: return emptyMap()
        return buildMap {
            put("mpris:trackid", Variant(s.trackId))
            if (np.durationSeconds > 0) put("mpris:length", Variant((np.durationSeconds * 1e6).roundToLong()))
            put("xesam:title", Variant(np.title))
            np.subtitle?.let { put("xesam:artist", Variant(listOf(it), "as")) }
            np.album?.let { put("xesam:album", Variant(it)) }
            artUri?.let { put("mpris:artUrl", Variant(it)) }
        }
    }

    /** Hands [command] to the playback while the shown state [offers] it. */
    private fun deliverIf(offers: (MediaState) -> Boolean, command: MediaCommand) {
        if (shown?.state?.let(offers) == true) commands.deliver(command)
    }

    /** The exported object: both MPRIS interfaces and their properties. Called on dbus-java's threads. */
    @Suppress("FunctionName")
    private inner class Exported : MprisRoot, MprisPlayer, Properties {
        override fun getObjectPath() = OBJECT_PATH

        override fun Raise() = commands.dispatch("Raise", raise)

        override fun Quit() = throw NotSupported("$identity quits from its own window")

        override fun Next() = deliverIf({ it.canSkipNext }, MediaCommand.Next)

        override fun Previous() = deliverIf({ it.canSkipPrevious }, MediaCommand.Previous)

        override fun Pause() = deliverIf({ it.canPlayPause }, MediaCommand.Pause)

        override fun PlayPause() {
            if (shown?.state?.canPlayPause != true) throw NotSupported("$identity can't pause what it shows now")
            commands.deliver(MediaCommand.TogglePause)
        }

        override fun Stop() = deliverIf({ true }, MediaCommand.Stop)

        override fun Play() = deliverIf({ it.canPlayPause }, MediaCommand.Play)

        override fun Seek(offset: Long) = deliverIf({ it.canSeek }, MediaCommand.SeekBy(offset / 1e6))

        override fun SetPosition(trackId: DBusPath, position: Long) {
            val s = shown ?: return
            // The spec: ignore a stale track id and a position outside the track.
            val lengthMicros = s.state.durationSeconds * 1e6
            if (!s.state.canSeek || trackId.path != s.trackId.path || position < 0 || position > lengthMicros) return
            commands.deliver(MediaCommand.SeekTo(position / 1e6))
        }

        override fun OpenUri(uri: String) = throw NotSupported("$identity opens no URIs from MPRIS")

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(_interfaceName: String, _propertyName: String): A =
            (GetAll(_interfaceName)[_propertyName] ?: throw UnknownProperty("no property $_propertyName on $_interfaceName")) as A

        override fun GetAll(_interfaceName: String): Map<String, Variant<*>> = when (_interfaceName) {
            ROOT -> rootProperties()
            PLAYER -> playerProperties(shown, withPosition = true)
            else -> throw UnknownInterface("no interface $_interfaceName")
        }

        // Rate is writable, as the spec's is: within the shown speed range, 0 pausing; nothing without one. Every other
        // property is read-only, Volume too: the session sets none of them.
        override fun <A : Any?> Set(_interfaceName: String, _propertyName: String, _value: A) {
            if (_interfaceName != PLAYER || _propertyName != "Rate") throw PropertyReadOnly("$_propertyName is read-only")
            val rate = ((_value as? Variant<*>)?.value ?: _value) as? Number ?: throw InvalidMethodArgument("Rate takes a double")
            val speeds = shown?.state?.speedRange ?: return
            if (rate.toDouble() == 0.0) deliverIf({ it.canPlayPause }, MediaCommand.Pause) else commands.deliver(MediaCommand.SetSpeed(rate.toDouble().coerceIn(speeds)))
        }
    }

    private companion object {
        const val TAG = "MPRIS"
        const val OBJECT_PATH = "/org/mpris/MediaPlayer2"
        const val ROOT = "org.mpris.MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"

        /** A position this far from where the controls extrapolate it is a seek: they hear of it as Seeked. */
        const val DRIFT_MICROS = 1_000_000.0
    }
}

/** The types of the MPRIS properties that aren't plain values, for the interfaces' introspection data. */
internal interface StringList : TypeRef<List<String>>
internal interface MetadataMap : TypeRef<Map<String, Variant<*>>>

@Suppress("FunctionName")
@DBusInterfaceName("org.mpris.MediaPlayer2")
@DBusProperty(name = "CanQuit", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanRaise", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "HasTrackList", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "Identity", type = String::class, access = Access.READ)
@DBusProperty(name = "DesktopEntry", type = String::class, access = Access.READ)
@DBusProperty(name = "SupportedUriSchemes", type = StringList::class, access = Access.READ)
@DBusProperty(name = "SupportedMimeTypes", type = StringList::class, access = Access.READ)
internal interface MprisRoot : DBusInterface {
    fun Raise()
    fun Quit()
}

@Suppress("FunctionName")
@DBusInterfaceName("org.mpris.MediaPlayer2.Player")
@DBusProperty(name = "PlaybackStatus", type = String::class, access = Access.READ)
@DBusProperty(name = "Rate", type = Double::class, access = Access.READ_WRITE)
@DBusProperty(name = "Metadata", type = MetadataMap::class, access = Access.READ)
@DBusProperty(name = "Volume", type = Double::class, access = Access.READ)
@DBusProperty(name = "Position", type = Long::class, access = Access.READ)
@DBusProperty(name = "MinimumRate", type = Double::class, access = Access.READ)
@DBusProperty(name = "MaximumRate", type = Double::class, access = Access.READ)
@DBusProperty(name = "CanGoNext", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanGoPrevious", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanPlay", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanPause", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanSeek", type = Boolean::class, access = Access.READ)
@DBusProperty(name = "CanControl", type = Boolean::class, access = Access.READ)
internal interface MprisPlayer : DBusInterface {
    fun Next()
    fun Previous()
    fun Pause()
    fun PlayPause()
    fun Stop()
    fun Play()
    fun Seek(offset: Long)
    fun SetPosition(trackId: DBusPath, position: Long)
    fun OpenUri(uri: String)

    /** The position jumped (µs from the start). */
    class Seeked(path: String, val position: Long) : DBusSignal(path, position)
}
