package dev.edde746.desktop.linux

import dev.edde746.desktop.ArtworkLoader
import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.MediaCommand
import dev.edde746.desktop.MediaCommands
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import dev.edde746.desktop.PlaybackStatus
import dev.edde746.desktop.loadBounded
import dev.edde746.desktop.offer
import dev.edde746.desktop.scheduledWorker
import dev.edde746.desktop.w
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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * [LinuxMediaControls] once dbus-java is known to be there. [LinuxMediaControls] itself names no dbus-java type: a
 * class that names one fails to load without dbus-java (NoClassDefFoundError) before its own code could check.
 */
internal fun mprisControls(
    appId: String,
    identity: String,
    loader: ArtworkLoader,
    raise: () -> Unit,
    dispatcher: Executor,
    log: DesktopLog,
): MediaSession {
    requireDBusJava("LinuxMediaControls")
    return MprisControls(appId, identity, loader, raise, dispatcher, log)
}

/** [LinuxMediaControls]' implementation over dbus-java. */
internal class MprisControls(
    private val appId: String,
    private val identity: String,
    private val loader: ArtworkLoader,
    private val raise: () -> Unit,
    dispatcher: Executor,
    private val log: DesktopLog,
    private val nanoTime: () -> Long = System::nanoTime,
) : MediaSession {
    private val busName = "org.mpris.MediaPlayer2.$appId"
    private val trackPath = "/" + appId.split('.').joinToString("/") { it.replace(Regex("[^A-Za-z0-9_]"), "_") } + "/track"
    private val thread = scheduledWorker("mpris")
    private val fetches = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = MediaCommands(dispatcher, log, TAG)

    // The mpris thread's state.
    private var connection: DBusConnection? = null
    private var ownedName: String? = null
    private var failed = false
    private var track = 0
    private val artwork = MprisArtwork(MprisArtwork.runtimeDirectory(System.getenv()) ?: Path.of(System.getProperty("java.io.tmpdir")), appId)
    private var artworkFetch: Job? = null
    private var correction: ScheduledFuture<*>? = null

    /** What the controls show: written on the mpris thread, read by the bus's. */
    @Volatile private var shown: Shown? = null

    /**
     * What the controls show since [atNanos].
     *
     * @param playback the playback its commands belong to ([MediaCommands.attach]).
     * @param heardMicros where the clients had the position at [atNanos]: they learn it from Seeked alone, and advance
     *   it at the published rate while the published status is "Playing" (a stall too).
     * @param artUri the `file://` URI of the artwork's private file, once loaded.
     */
    private data class Shown(
        val state: MediaState,
        val trackId: DBusPath,
        val atNanos: Long,
        val playback: Long,
        val heardMicros: Double,
        val artUri: String?,
    ) {
        /** Where the playback is at [nanos]. */
        fun positionMicros(nanos: Long): Double =
            advanced(state.positionSeconds * 1e6, state.status == PlaybackStatus.PLAYING && state.positionAdvances, nanos)

        /** Where the clients have it at [nanos]. */
        fun heardMicros(nanos: Long): Double = advanced(heardMicros, state.playing, nanos)

        private fun advanced(micros: Double, advances: Boolean, nanos: Long): Double {
            val now = if (advances) micros + (nanos - atNanos) / 1e3 * state.rate else micros
            return (if (state.durationSeconds > 0) now.coerceAtMost(state.durationSeconds * 1e6) else now).coerceAtLeast(0.0)
        }
    }

    override fun show(state: MediaState, onCommand: (MediaCommand) -> Unit) = commands.attach(onCommand) { playback ->
        val at = nanoTime()
        post {
            val bus = connection ?: connect() ?: return@post
            val previous = shown
            val sameTrack = previous != null && previous.state.sameTrack(state)
            val sameArtwork = previous != null && previous.state.artworkUrl == state.artworkUrl
            val arrived = Shown(
                state = state,
                trackId = if (sameTrack) previous.trackId else DBusPath("$trackPath/${++track}"),
                atNanos = at,
                playback = playback,
                heardMicros = 0.0, // the spec: clients take a new track to start at 0
                artUri = if (sameArtwork) previous.artUri else null,
            )
            val position = arrived.positionMicros(at)
            val heard = if (sameTrack) previous.heardMicros(at) else 0.0
            val jumped = abs(position - heard) > DRIFT_MICROS
            // A new player's clients read the position with everything else.
            val next = arrived.copy(heardMicros = if (jumped || ownedName == null) position else heard)
            shown = next
            if (!sameArtwork) loadArtwork(state.artworkUrl)
            if (ownedName == null) {
                bus.exportObject(OBJECT_PATH, Exported())
                ownedName = requestName(bus)
            } else {
                publishChanges(bus, previous, next)
                if (jumped) bus.sendMessage(MprisPlayer.Seeked(OBJECT_PATH, next.positionMicros(nanoTime()).roundToLong()))
            }
            scheduleCorrection()
        }
    }

    /**
     * While it plays and the position stands still, the clients count on at the published rate, which MPRIS doesn't let
     * be 0: tells them the position once they are [CREEP_MICROS] past it, and again each time.
     */
    private fun scheduleCorrection() {
        correction?.cancel(false)
        correction = null
        val s = shown ?: return
        if (ownedName == null || s.state.positionAdvances || !s.state.playing || s.state.rate <= 0) return
        val now = nanoTime()
        val position = s.positionMicros(now)
        // The clients count no further than the end.
        if (s.state.durationSeconds > 0 && s.state.durationSeconds * 1e6 - position < CREEP_MICROS) return
        val nanos = (position + CREEP_MICROS - s.heardMicros(now)) / s.state.rate * 1e3
        correction = try {
            thread.schedule({ guarded(::correctClients) }, nanos.toLong() + 1, TimeUnit.NANOSECONDS)
        } catch (_: RejectedExecutionException) {
            null // [close] has shut the thread down meanwhile.
        }
    }

    private fun correctClients() {
        val bus = connection ?: return
        val s = shown ?: return
        val now = nanoTime()
        val position = s.positionMicros(now)
        if (s.heardMicros(now) - position >= CREEP_MICROS) {
            shown = s.copy(atNanos = now, heardMicros = position)
            bus.sendMessage(MprisPlayer.Seeked(OBJECT_PATH, position.roundToLong()))
        }
        scheduleCorrection()
    }

    override fun hide() = commands.detach { token ->
        post {
            if (!commands.hides(token)) return@post
            shown = null
            scheduleCorrection()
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
            loadArtwork(null)
        }
    }

    override fun close() {
        if (!commands.close()) return
        fetches.cancel()
        val queued = thread.offer {
            correction?.cancel(false)
            // Each cleanup on its own: an artwork that can't go (its runtime directory already gone) still lets the
            // player leave the bus.
            try {
                artwork.clear()
            } catch (e: Exception) {
                log.w(TAG, e) { "MPRIS artwork cleanup failed" }
            } finally {
                try {
                    connection?.close()
                } catch (e: Exception) {
                    log.w(TAG, e) { "MPRIS connection close failed" }
                }
                connection = null
            }
        }
        if (!queued) return
        thread.shutdown()
        thread.awaitTermination(3, TimeUnit.SECONDS)
    }

    /**
     * Runs [block] on the mpris thread unless the bus turned out to be unavailable or [close] has begun (its release
     * is the thread's last work); failures are logged, not thrown.
     */
    private fun post(block: () -> Unit) {
        thread.offer { guarded(block) }
    }

    private fun guarded(block: () -> Unit) {
        if (failed || commands.isClosed) return
        try {
            block()
        } catch (e: Exception) {
            log.w(TAG, e) { "MPRIS update failed" }
        }
    }

    /**
     * Takes the artwork away, then fetches [url]'s bytes (if any) off this thread and publishes the metadata with
     * their file. Drops a fetch still under way.
     */
    private fun loadArtwork(url: String?) {
        artworkFetch?.cancel()
        artwork.clear()
        if (url == null) return
        artworkFetch = fetches.launch {
            val bytes = loader.loadBounded(url, log, TAG) ?: return@launch
            post {
                val bus = connection ?: return@post
                val previous = shown?.takeIf { it.state.artworkUrl == url } ?: return@post
                val next = previous.copy(artUri = artwork.write(bytes))
                shown = next
                publishChanges(bus, previous, next)
            }
        }
    }

    /** Sends the Player properties that differ between [previous] and [next] as PropertiesChanged. */
    private fun publishChanges(bus: DBusConnection, previous: Shown?, next: Shown) {
        val before = playerProperties(previous)
        val changed = playerProperties(next).filter { (name, value) -> before[name] != value }
        if (changed.isNotEmpty()) bus.sendMessage(Properties.PropertiesChanged(OBJECT_PATH, PLAYER, changed, emptyList()))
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
        ).apply { if (withPosition) put("Position", Variant(s?.positionMicros(nanoTime())?.roundToLong() ?: 0L)) }
    }

    /** The metadata of [s]: its artwork as the private copy's URI, never as [MediaState.artworkUrl]. */
    private fun metadata(s: Shown?): Map<String, Variant<*>> {
        val np = s?.state ?: return emptyMap()
        return buildMap {
            put("mpris:trackid", Variant(s.trackId))
            if (np.durationSeconds > 0) put("mpris:length", Variant((np.durationSeconds * 1e6).roundToLong()))
            put("xesam:title", Variant(np.title))
            np.subtitle?.let { put("xesam:artist", Variant(listOf(it), "as")) }
            np.album?.let { put("xesam:album", Variant(it)) }
            s.artUri?.let { put("mpris:artUrl", Variant(it)) }
        }
    }

    /** Hands [command] to the playback shown while its state [offers] it. */
    private fun deliverIf(offers: (MediaState) -> Boolean, command: MediaCommand) {
        val s = shown ?: return
        if (offers(s.state)) commands.deliver(command, s.playback)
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
            val s = shown
            if (s == null || !s.state.canPlayPause) throw NotSupported("$identity can't pause what it shows now")
            commands.deliver(MediaCommand.TogglePause, s.playback)
        }

        override fun Stop() = deliverIf({ true }, MediaCommand.Stop)

        override fun Play() = deliverIf({ it.canPlayPause }, MediaCommand.Play)

        override fun Seek(offset: Long) = deliverIf({ it.canSeek }, MediaCommand.SeekBy(offset / 1e6))

        override fun SetPosition(trackId: DBusPath, position: Long) {
            val s = shown ?: return
            // The spec: ignore a stale track id and a position outside the track.
            val lengthMicros = s.state.durationSeconds * 1e6
            if (!s.state.canSeek || trackId.path != s.trackId.path || position < 0 || position > lengthMicros) return
            commands.deliver(MediaCommand.SeekTo(position / 1e6), s.playback)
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

        // Rate is writable, as the spec's is: a finite speed within the shown speed range, 0 pausing (as the spec asks of
        // a 0); read-only while the state has no range. Every other property is read-only, Volume too: the session
        // sets none of them.
        override fun <A : Any?> Set(_interfaceName: String, _propertyName: String, _value: A) {
            if (_interfaceName != PLAYER || _propertyName != "Rate") throw PropertyReadOnly("$_propertyName is read-only")
            val rate = (((_value as? Variant<*>)?.value ?: _value) as? Number)?.toDouble() ?: throw InvalidMethodArgument("Rate takes a double")
            if (!rate.isFinite()) throw InvalidMethodArgument("Rate takes a finite speed, not $rate")
            val s = shown
            val speeds = s?.state?.speedRange ?: throw PropertyReadOnly("$identity can't change the speed of what it shows now")
            when {
                rate == 0.0 -> if (s.state.canPlayPause) commands.deliver(MediaCommand.Pause, s.playback)
                rate !in speeds -> throw InvalidMethodArgument("Rate takes a speed from ${speeds.start} to ${speeds.endInclusive}, not $rate")
                else -> commands.deliver(MediaCommand.SetSpeed(rate), s.playback)
            }
        }
    }

    private companion object {
        const val TAG = "MPRIS"
        const val OBJECT_PATH = "/org/mpris/MediaPlayer2"
        const val ROOT = "org.mpris.MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"

        /** Clients this far from the position hear of it as Seeked. */
        const val DRIFT_MICROS = 1_000_000.0

        /** Clients this far past a position that stands still are told it. */
        const val CREEP_MICROS = 2_000_000.0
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
