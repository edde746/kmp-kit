package com.edde746.desktop

/**
 * The OS media controls of a desktop app (Windows' System Media Transport Controls, Linux's MPRIS): the media overlay,
 * the lock screen, the desktop's media applets and the media keys show what plays and control it. One playback at a
 * time uses them. Neither implementation hands [MediaState.artworkUrl] to the OS: an image URL can carry a user's key,
 * which the OS would fetch outside the app's own client and MPRIS would publish to every client on the session bus.
 * Each loads the bytes through the app's loader and gives the OS the bytes or a private copy.
 *
 * Commands from the OS reach the app's `onCommand` callback on the OS's or the bus's threads: the app hands them to its
 * own thread, and drops one that arrives after [hide].
 */
interface MediaSession : AutoCloseable {
    /** Shows [state]: the first call of a playback puts the controls up, the next ones update them. */
    fun show(state: MediaState)

    /** The playback ended: the controls go away. */
    fun hide()

    /** Releases the controls for good (the app closes). */
    override fun close()
}

/**
 * What the OS media controls show. While [status] is [PlaybackStatus.PLAYING] the OS advances the position itself from
 * [positionSeconds] at [rate], counting from when it received this value: show a new one on a seek or a drift, not
 * on every frame.
 *
 * @param subtitle the secondary line (an episode's), or null.
 * @param artworkUrl the image the controls show, which the app's artwork loader fetches; null for none. A change of
 *   it loads the new image; the old one goes at once.
 * @param durationSeconds 0 while unknown.
 * @param rate the playback speed (1.0 is normal speed).
 * @param canPlayPause the OS may offer play and pause.
 * @param canSeek the OS may offer a seek bar ([MediaCommand.SeekTo]) and seek by an offset ([MediaCommand.SeekBy]).
 * @param canSkipNext the OS may offer a next button ([MediaCommand.Next]).
 * @param canSkipPrevious the OS may offer a previous button ([MediaCommand.Previous]).
 */
data class MediaState(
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
) {
    /** The playback plays, or plays as soon as it has the data: the OS shows a pause button. */
    val playing: Boolean get() = status == PlaybackStatus.PLAYING || status == PlaybackStatus.BUFFERING
}

enum class PlaybackStatus {
    /** Waiting for data; it plays once it has it. */
    BUFFERING,
    PLAYING,
    PAUSED,

    /** Ended or failed: nothing plays until the user acts in the app. */
    STOPPED,
}

/** What the OS media controls ask of the playback: their buttons, the seek bar, media keys. */
sealed interface MediaCommand {
    data object Play : MediaCommand
    data object Pause : MediaCommand
    data object TogglePause : MediaCommand

    /** Seek to [seconds] from the start (the OS's seek bar). */
    data class SeekTo(val seconds: Double) : MediaCommand

    /** Seek by [seconds] from the shown position; negative goes back. */
    data class SeekBy(val seconds: Double) : MediaCommand

    data object Next : MediaCommand
    data object Previous : MediaCommand
    data object Stop : MediaCommand
}

/**
 * Loads the artwork at a [MediaState.artworkUrl] through the app's own client: its bytes, or null when there are none
 * (the app logs why). Called off the app's threads; cancelled when a newer artwork or the playback's end replaces it.
 */
fun interface ArtworkLoader {
    suspend fun load(url: String): ByteArray?
}
