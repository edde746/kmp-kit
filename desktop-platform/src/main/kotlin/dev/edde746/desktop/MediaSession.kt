package dev.edde746.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.EventQueue
import java.util.concurrent.Executor

/**
 * The OS media controls of a desktop app (Windows' System Media Transport Controls, Linux's MPRIS): the media overlay,
 * the lock screen, the desktop's media applets and the media keys show what plays and control it. One playback at a
 * time uses them. Neither implementation hands [MediaState.artworkUrl] to the OS: an image URL can carry a user's key,
 * which the OS would fetch outside the app's own client and MPRIS would publish to every client on the session bus.
 * Each loads the bytes through the app's [ArtworkLoader] and gives the OS the bytes or a private copy.
 *
 * Commands: the OS's commands arrive on the OS's or the bus's threads, and each runs the playback's handler (the
 * `onCommand` of the latest [show]) through the session's dispatcher: the AWT event thread unless the app gives
 * another ([onEventThread]). Only commands the shown state offers come through (play and pause while
 * [MediaState.canPlayPause], a seek while [MediaState.canSeek], …). A command belongs to the playback whose controls
 * the session had published to the OS when the command arrived: once [hide] or [close] has begun, no command of that
 * playback starts, even under a later [show]'s handler; a command arriving while the controls still show the hidden
 * playback (a later [show] not published yet) or none reaches no handler; a [show] of the same playback hands its new
 * handler the commands still queued. The OS tells nothing of what its user saw: a command the user gave on the old
 * controls that arrives only once a new [show]'s are published goes to the new playback. [show], [hide] and [close]
 * never wait for a handler, so a handler may call them and may wait for the thread that does. A command the dispatcher
 * had already taken up when [hide] began can still be running as it returns; called on the dispatcher's thread (the
 * event thread by default), [hide] has none running then. What a handler throws is logged.
 */
public interface MediaSession : AutoCloseable {
    /**
     * Shows [state]: the first call of a playback puts the controls up, the next ones update them. Until [hide] or
     * [close], the OS's commands go to [onCommand], through the session's dispatcher.
     */
    public fun show(state: MediaState, onCommand: (MediaCommand) -> Unit)

    /** The playback ended: the controls go away, and no command of it starts from now on. */
    public fun hide()

    /**
     * Releases the controls for good (the app closes); no command starts from now on, and [show] does nothing. Only the
     * first call releases them: a later or concurrent one returns at once.
     */
    override fun close()

    public companion object {
        /** The dispatcher of the commands by default: the AWT event thread (Compose Desktop's main thread). */
        public val onEventThread: Executor = Executor { EventQueue.invokeLater(it) }
    }
}

/**
 * What the OS media controls show. While [status] is [PlaybackStatus.PLAYING] the OS advances the position itself from
 * [positionSeconds] at [rate], counting from when it received this value: show a new one on a seek or a drift, not
 * on every frame.
 *
 * A data class on purpose: an app derives each state from the last one (`copy(positionSeconds = …)`) and the controls
 * compare states by value. A field added later is a binary change of its constructor and `copy`, which the library's
 * ABI check names; new fields come last, with defaults, so source that names its arguments keeps compiling.
 *
 * @param subtitle the secondary line: an episode's, or a track's artist ([MediaKind.MUSIC]); or null.
 * @param artworkUrl the image the controls show, which the app's artwork loader fetches; null for none. A change of
 *   it loads the new image; the old one goes at once.
 * @param durationSeconds 0 while unknown.
 * @param rate the playback speed (1.0 is normal speed).
 * @param canPlayPause the OS may offer play and pause.
 * @param canSeek the OS may offer a seek bar ([MediaCommand.SeekTo]) and seek by an offset ([MediaCommand.SeekBy]).
 * @param canSkipNext the OS may offer a next button ([MediaCommand.Next]).
 * @param canSkipPrevious the OS may offer a previous button ([MediaCommand.Previous]).
 * @param speedRange the speeds the OS may set ([MediaCommand.SetSpeed]: MPRIS's writable Rate, whose MinimumRate and
 *   MaximumRate it is); null while the speed can't change from the OS.
 * @param kind a video or a music track: a track shows as music to the OS (SMTC's music type, with the [subtitle] as
 *   its artist and its [album]).
 * @param album the album (a track's), or null: MPRIS's `xesam:album`, and SMTC's album title for a track.
 * @param trackKey what tells one track from another (an item's id): a new key is a new track for the OS (its position
 *   and seek bar start over), the same key the same track however its titles change. Null: the title and subtitle.
 */
public data class MediaState(
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
    val durationSeconds: Double,
    val positionSeconds: Double,
    val rate: Double,
    val status: PlaybackStatus,
    val canPlayPause: Boolean,
    val canSeek: Boolean,
    val canSkipNext: Boolean,
    val canSkipPrevious: Boolean,
    val speedRange: ClosedFloatingPointRange<Double>? = null,
    val kind: MediaKind = MediaKind.VIDEO,
    val album: String? = null,
    val trackKey: String? = null,
) {
    /** The playback plays, or plays as soon as it has the data: the OS shows a pause button. */
    val playing: Boolean get() = status == PlaybackStatus.PLAYING || status == PlaybackStatus.BUFFERING

    /** [other] is this state's track: the same [trackKey], or without one on either, the same title and subtitle. */
    internal fun sameTrack(other: MediaState): Boolean =
        if (trackKey != null || other.trackKey != null) trackKey == other.trackKey else title == other.title && subtitle == other.subtitle
}

public enum class PlaybackStatus {
    /** Waiting for data; it plays once it has it. */
    BUFFERING,
    PLAYING,
    PAUSED,

    /** Ended or failed: nothing plays until the user acts in the app. */
    STOPPED,
}

/** What plays, as the OS shows it. */
public enum class MediaKind { VIDEO, MUSIC }

/** What the OS media controls ask of the playback: their buttons, the seek bar, the rate, media keys. */
public sealed interface MediaCommand {
    public data object Play : MediaCommand
    public data object Pause : MediaCommand
    public data object TogglePause : MediaCommand

    /** Seek to [seconds] from the start (the OS's seek bar). */
    public data class SeekTo(val seconds: Double) : MediaCommand

    /** Seek by [seconds] from the shown position; negative goes back. */
    public data class SeekBy(val seconds: Double) : MediaCommand

    /** Play at [speed], within the shown [MediaState.speedRange]. */
    public data class SetSpeed(val speed: Double) : MediaCommand

    public data object Next : MediaCommand
    public data object Previous : MediaCommand
    public data object Stop : MediaCommand
}

/**
 * Loads the artwork at a [MediaState.artworkUrl] through the app's own client: its bytes, or null when there are none
 * or they are over `maxBytes` (stop reading there; the app logs why). Called off the app's threads; cancelled when a
 * newer artwork or the playback's end replaces it, or after 20 s. Bytes over `maxBytes` (8 MiB) are dropped.
 */
public fun interface ArtworkLoader {
    public suspend fun load(url: String, maxBytes: Int): ByteArray?
}

/**
 * The OS's commands of one [MediaSession]: each runs the handler [attach]ed last on [dispatcher], unless [detach]
 * came first. A command belongs to a playback: the one [attach] answered for the controls the session published, which
 * the session hands [deliver] with each command from them. [detach] (the playback's hide) ends that playback, so a
 * command of it, queued or still arriving, reaches no handler, not even one attached after it; a new handler of the
 * same playback (a show refresh) gets it. [close] ends the last playback for good: nothing [attach]es after it.
 *
 * The session's own work for a show or a hide runs later, on its thread: it asks [publishes] or [hides] there first,
 * and drops the work of a call another one overtook (a hide, a close, or a later show of the same playback: each
 * [attach] is numbered), so the controls end as the last of the calls left them, and none of it runs once [close] has
 * begun. [lock] guards the handler, the playback, the numbers and [closed] only, never the app's handler: a command
 * takes its handler under it, then runs it, so [attach], [detach] and [close] never wait for a handler, and none starts
 * once one of them has taken the lock.
 */
internal class MediaCommands(private val dispatcher: Executor, private val log: DesktopLog, private val tag: String) {
    /** One [attach]: the [playback] its commands belong to, and its place among the session's shows. */
    class Show(val playback: Long, val sequence: Long)

    private val lock = Any()

    /** The latest playback's handler; null once [detach]ed. Guarded by [lock]. */
    private var handler: ((MediaCommand) -> Unit)? = null

    /** The playback commands now belong to; each [detach] ends one. Guarded by [lock]. */
    private var playback = 0L

    /** The last [attach]'s number, and the number of the last show [publishes] let through. Guarded by [lock]. */
    private var attached = 0L
    private var published = 0L

    /** [close]d: no handler attaches any more. Guarded by [lock]. */
    private var closed = false

    /**
     * Makes [handler] the playback's: the show, whose playback the session publishes with the shown state; null, and
     * nothing attached, once [close]d.
     */
    fun attach(handler: (MediaCommand) -> Unit): Show? = synchronized(lock) {
        if (closed) return null
        this.handler = handler
        Show(playback, ++attached)
    }

    /** Ends the playback: the token its hide's work asks [hides] with. */
    fun detach(): Long = synchronized(lock) {
        handler = null
        ++playback
    }

    /**
     * Ends the playback, and the session's commands with it, for good: true for the one call that did, which releases
     * the session's controls; false for every later one.
     */
    fun close(): Boolean = synchronized(lock) {
        if (closed) return false
        closed = true
        playback++
        handler = null
        true
    }

    /**
     * Whether [show]'s work is still to be done, on the session's thread as it starts it: no hide or close since its
     * [attach], and no later show's work done already. True marks it done.
     */
    fun publishes(show: Show): Boolean = synchronized(lock) {
        if (closed || playback != show.playback || show.sequence < published) return false
        published = show.sequence
        true
    }

    /** Whether a hide's work for [token] (what [detach] answered) is still to be done: no show or close since. */
    fun hides(token: Long): Boolean = synchronized(lock) { !closed && playback == token && handler == null }

    /** Whether [close] has begun: the session's thread does nothing more but release its controls. */
    val isClosed: Boolean get() = synchronized(lock) { closed }

    /**
     * Hands [command], from the controls published for [published] (what [attach] answered), to the dispatcher; on the
     * OS's or the bus's thread. Dropped unless that playback is the current one and has a handler.
     */
    fun deliver(command: MediaCommand, published: Long) {
        if (synchronized(lock) { handler == null || playback != published }) return
        dispatch("a $command command") {
            val current = synchronized(lock) { handler.takeIf { playback == published } } ?: return@dispatch
            try {
                current(command)
            } catch (e: Throwable) {
                log.e(tag, e) { "the app's media command handler failed on $command" }
            }
        }
    }

    /** Runs [task] on the dispatcher; one the dispatcher refuses (the app shut it down) is logged. */
    fun dispatch(what: String, task: () -> Unit) {
        try {
            dispatcher.execute(task)
        } catch (e: RuntimeException) {
            log.w(tag, e) { "the app's dispatcher refused $what" }
        }
    }
}

/** The longest artwork the OS gets. */
internal const val MAX_ARTWORK_BYTES = 8 shl 20

/** How long an artwork may take to load. */
internal const val ARTWORK_DEADLINE_MILLIS = 20_000L

/**
 * The artwork at [url] through this loader, within [deadlineMillis] and [maxBytes]; null otherwise, when there is none,
 * or when it failed (logged by its type alone: a message could hold the URL).
 */
internal suspend fun ArtworkLoader.loadBounded(
    url: String,
    log: DesktopLog,
    tag: String,
    maxBytes: Int = MAX_ARTWORK_BYTES,
    deadlineMillis: Long = ARTWORK_DEADLINE_MILLIS,
): ByteArray? {
    var answered = false
    val bytes = try {
        withTimeoutOrNull(deadlineMillis) { load(url, maxBytes).also { answered = true } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.w(tag) { "artwork didn't load: ${e.javaClass.simpleName}" }
        return null
    }
    if (!answered) log.w(tag) { "artwork didn't load within $deadlineMillis ms" }
    if (bytes == null) return null
    if (bytes.size > maxBytes) {
        log.w(tag) { "artwork over $maxBytes bytes: dropped" }
        return null
    }
    return bytes.takeIf { it.isNotEmpty() }
}
