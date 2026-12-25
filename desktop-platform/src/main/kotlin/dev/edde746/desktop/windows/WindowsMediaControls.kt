package dev.edde746.desktop.windows

import dev.edde746.desktop.ArtworkLoader
import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.MediaCommand
import dev.edde746.desktop.MediaCommands
import dev.edde746.desktop.MediaKind
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import dev.edde746.desktop.PlaybackStatus
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.loadBounded
import dev.edde746.desktop.offer
import dev.edde746.desktop.w
import dev.edde746.desktop.worker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * The System Media Transport Controls of the app's window ([MediaSession] on Windows): the media overlay (volume and
 * media keys), the lock screen and other apps' media sessions show what plays, and the media keys control it while the
 * app is in the background.
 *
 * Every Windows Runtime call ([WinRt]) runs on one thread of the multithreaded apartment. Failures go to [log].
 *
 * @param window the window's HWND, or 0 while there is none: the controls attach on the first [show] that finds one.
 *   Called on [show]'s thread.
 */
public class WindowsMediaControls(
    private val loader: ArtworkLoader,
    private val window: () -> Long,
    dispatcher: Executor,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : MediaSession {
    private val thread = worker("smtc")
    private val fetches = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = MediaCommands(dispatcher, log, TAG)

    // The smtc thread's state.
    private var controls: Controls? = null
    private var artwork: Job? = null
    private var initialized = false
    private var failed = false

    /** The controls may be up, even if what they show failed to apply. */
    private var enabled = false

    /** What the controls show: written on the smtc thread, read by the runtime's. */
    @Volatile private var shown: Shown? = null

    /** [playback]: the one its commands belong to ([MediaCommands.attach]). */
    private class Shown(val state: MediaState, val playback: Long)

    /** The window's controls with their event handlers attached; [release] undoes all of it. */
    private class Controls(val smtc: MemorySegment, val smtc2: MemorySegment, val updater: MemorySegment, val release: () -> Unit)

    override fun show(state: MediaState, onCommand: (MediaCommand) -> Unit) {
        if (commands.isClosed) return
        val hwnd = window()
        commands.attach(onCommand) { playback ->
            post {
                if (controls == null && hwnd != 0L) controls = attach(hwnd)
                controls?.let { apply(it, state, playback) }
            }
        }
    }

    override fun hide(): Unit = commands.detach { token ->
        post {
            if (commands.hides(token)) controls?.let(::hide)
        }
    }

    /**
     * Runs [block] on the smtc thread (joining the multithreaded apartment first) unless the controls turned out to be
     * unavailable or [close] has begun (its release is the thread's last work); a failure is logged, not thrown, and a
     * failure to attach disables the controls for the app's run.
     */
    private fun post(block: () -> Unit) {
        thread.offer {
            if (failed || commands.isClosed) return@offer
            try {
                if (!initialized) {
                    check(WinRt.initializeThread()) { "RoInitialize failed" }
                    initialized = true
                }
                block()
            } catch (e: Exception) {
                if (controls == null) failed = true
                log.w(TAG, e) { if (failed) "media controls unavailable" else "media controls update failed" }
            }
        }
    }

    /** Hands [command] to the playback shown while its state [offers] it; on the runtime's thread. */
    private fun deliverIf(offers: (MediaState) -> Boolean, command: MediaCommand) {
        val s = shown ?: return
        if (offers(s.state)) commands.deliver(command, s.playback)
    }

    /** Releases the controls once: only the first of concurrent calls queues the release (and the one RoUninitialize). */
    override fun close() {
        if (!commands.close()) return
        fetches.cancel()
        val queued = thread.offer {
            try {
                controls?.let {
                    try {
                        hide(it)
                    } finally {
                        it.release()
                    }
                }
            } catch (e: Exception) {
                log.w(TAG, e) { "media controls release failed" }
            } finally {
                if (initialized) WinRt.uninitializeThread()
            }
        }
        if (!queued) return
        thread.shutdown()
        thread.awaitTermination(3, TimeUnit.SECONDS)
    }

    /** The controls of the window [hwnd]; a failure releases what was made until then. */
    private fun attach(hwnd: Long): Controls {
        val releases = ArrayDeque<() -> Unit>()
        val release = { releases.forEach { it() } }
        try {
            val interop = WinRt.activationFactory(SMTC_CLASS, IID_INTEROP)
            val smtc = try {
                WinRt.invokeForObject("GetForWindow", interop, 6, MemorySegment.ofAddress(hwnd), IID_SMTC)
            } finally {
                WinRt.release(interop)
            }
            releases.addFirst { WinRt.release(smtc) }
            val smtc2 = WinRt.queryInterface(smtc, IID_SMTC2)
            releases.addFirst { WinRt.release(smtc2) }
            val updater = WinRt.invokeForObject("get_DisplayUpdater", smtc, 8)
            releases.addFirst { WinRt.release(updater) }
            WinRt.invoke("put_IsStopEnabled", smtc, 15, true)

            val button = WinRt.Delegate(IID_BUTTON_HANDLER, log) { _, args ->
                when (WinRt.invokeForInt("get_Button", args, 6)) {
                    BUTTON_PLAY -> deliverIf({ it.canPlayPause }, MediaCommand.Play)
                    BUTTON_PAUSE -> deliverIf({ it.canPlayPause }, MediaCommand.Pause)
                    BUTTON_STOP -> deliverIf({ true }, MediaCommand.Stop)
                    BUTTON_NEXT -> deliverIf({ it.canSkipNext }, MediaCommand.Next)
                    BUTTON_PREVIOUS -> deliverIf({ it.canSkipPrevious }, MediaCommand.Previous)
                }
            }
            releases.addFirst { button.release() }
            val buttonToken = WinRt.invokeForLong("add_ButtonPressed", smtc, 32, button.pointer)
            releases.addFirst { WinRt.call(smtc, 33, buttonToken) }

            val position = WinRt.Delegate(IID_POSITION_HANDLER, log) { _, args ->
                val ticks = WinRt.invokeForLong("get_RequestedPlaybackPosition", args, 6)
                deliverIf({ it.canSeek }, MediaCommand.SeekTo(ticks / TICKS_PER_SECOND))
            }
            releases.addFirst { position.release() }
            val positionToken = WinRt.invokeForLong("add_PlaybackPositionChangeRequested", smtc2, 13, position.pointer)
            releases.addFirst { WinRt.call(smtc2, 14, positionToken) }
            return Controls(smtc, smtc2, updater, release)
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    private fun apply(controls: Controls, next: MediaState, playback: Long) {
        val smtc = controls.smtc
        val updater = controls.updater
        val before = shown?.state
        if (before == null) {
            enabled = true
            WinRt.invoke("put_IsEnabled", smtc, 11, true)
        }
        if (before == null || before.kind != next.kind || before.title != next.title || before.subtitle != next.subtitle || before.album != next.album) {
            if (next.kind == MediaKind.MUSIC) showTrack(updater, next) else showVideo(updater, next)
            WinRt.invoke("Update", updater, 17)
        }
        if (before == null || before.artworkUrl != next.artworkUrl) loadThumbnail(updater, next.artworkUrl)
        if (before == null || before.status != next.status) WinRt.invoke("put_PlaybackStatus", smtc, 7, statusCode(next.status))
        if (before == null || before.canPlayPause != next.canPlayPause) {
            WinRt.invoke("put_IsPlayEnabled", smtc, 13, next.canPlayPause)
            WinRt.invoke("put_IsPauseEnabled", smtc, 17, next.canPlayPause)
        }
        if (before == null || before.canSkipNext != next.canSkipNext) WinRt.invoke("put_IsNextEnabled", smtc, 27, next.canSkipNext)
        if (before == null || before.canSkipPrevious != next.canSkipPrevious) WinRt.invoke("put_IsPreviousEnabled", smtc, 25, next.canSkipPrevious)
        if (before == null || before.timelineRate != next.timelineRate) WinRt.invoke("put_PlaybackRate", controls.smtc2, 11, next.timelineRate)
        if (before == null || !before.sameTimeline(next)) updateTimeline(controls.smtc2, next.durationSeconds, next.positionSeconds, next.canSeek)
        shown = Shown(next, playback)
    }

    /** A video: the title and the subtitle. */
    private fun showVideo(updater: MemorySegment, next: MediaState) {
        WinRt.invoke("put_Type", updater, 7, MEDIA_TYPE_VIDEO)
        val video = WinRt.invokeForObject("get_VideoProperties", updater, 13)
        try {
            WinRt.withHString(next.title) { WinRt.invoke("put_Title", video, 7, it) }
            WinRt.withHString(next.subtitle.orEmpty()) { WinRt.invoke("put_Subtitle", video, 9, it) }
        } finally {
            WinRt.release(video)
        }
    }

    /** A music track: the title, the subtitle as its artist, and the album. */
    private fun showTrack(updater: MemorySegment, next: MediaState) {
        WinRt.invoke("put_Type", updater, 7, MEDIA_TYPE_MUSIC)
        val track = WinRt.invokeForObject("get_MusicProperties", updater, 12)
        try {
            WinRt.withHString(next.title) { WinRt.invoke("put_Title", track, 7, it) }
            WinRt.withHString(next.subtitle.orEmpty()) { WinRt.invoke("put_Artist", track, 11, it) }
            val album = WinRt.queryInterface(track, IID_MUSIC_PROPERTIES2)
            try {
                WinRt.withHString(next.album.orEmpty()) { WinRt.invoke("put_AlbumTitle", album, 7, it) }
            } finally {
                WinRt.release(album)
            }
        } finally {
            WinRt.release(track)
        }
    }

    private fun hide(controls: Controls) {
        artwork?.cancel()
        shown = null
        if (!enabled) return
        WinRt.invoke("put_PlaybackStatus", controls.smtc, 7, STATUS_CLOSED)
        WinRt.invoke("ClearAll", controls.updater, 16)
        WinRt.invoke("Update", controls.updater, 17)
        WinRt.invoke("put_IsEnabled", controls.smtc, 11, false)
        enabled = false
    }

    /**
     * Clears the thumbnail, then fetches [url]'s image for it off this thread and shows it once it has loaded. A newer
     * artwork, or the end of the playback, drops a fetch still under way.
     */
    private fun loadThumbnail(updater: MemorySegment, url: String?) {
        artwork?.cancel()
        WinRt.invoke("put_Thumbnail", updater, 11, MemorySegment.NULL)
        WinRt.invoke("Update", updater, 17)
        if (url == null) return
        artwork = fetches.launch {
            val image = loader.loadBounded(url, log, TAG) ?: return@launch
            post {
                if (shown?.state?.artworkUrl != url) return@post
                setThumbnail(updater, image)
                WinRt.invoke("Update", updater, 17)
            }
        }
    }

    /**
     * [image] as the thumbnail: a memory stream holding a copy of it (`SHCreateMemStream`) as a Windows Runtime stream
     * (`CreateRandomAccessStreamOverStream`), referenced by `RandomAccessStreamReference.CreateFromStream`.
     */
    private fun setThumbnail(updater: MemorySegment, image: ByteArray) {
        val streams = WinRt.activationFactory(STREAM_REFERENCE_CLASS, IID_STREAM_REFERENCE_STATICS)
        var memory: MemorySegment? = null
        var stream: MemorySegment? = null
        var reference: MemorySegment? = null
        try {
            memory = Arena.ofConfined().use { a -> Shell.shCreateMemStream.invokeWithArguments(a.allocateFrom(JAVA_BYTE, *image), image.size) as MemorySegment }
            check(memory.address() != 0L) { "SHCreateMemStream failed" }
            stream = Arena.ofConfined().use { a ->
                val out = a.allocate(ADDRESS)
                WinRt.check("CreateRandomAccessStreamOverStream", Shell.createRandomAccessStreamOverStream.int(memory, BSOS_DEFAULT, IID_RANDOM_ACCESS_STREAM, out))
                out.get(ADDRESS, 0)
            }
            reference = WinRt.invokeForObject("RandomAccessStreamReference.CreateFromStream", streams, 8, stream)
            WinRt.invoke("put_Thumbnail", updater, 11, reference)
        } finally {
            WinRt.release(reference)
            WinRt.release(stream)
            WinRt.release(memory)
            WinRt.release(streams)
        }
    }

    /** The seek range is the whole file where [canSeek], else empty (no seek bar). */
    private fun updateTimeline(smtc2: MemorySegment, durationSeconds: Double, positionSeconds: Double, canSeek: Boolean) {
        val instance = WinRt.activateInstance(TIMELINE_CLASS)
        val timeline = try {
            WinRt.queryInterface(instance, IID_TIMELINE)
        } finally {
            WinRt.release(instance)
        }
        try {
            val end = ticks(durationSeconds)
            WinRt.invoke("put_StartTime", timeline, 7, 0L)
            WinRt.invoke("put_EndTime", timeline, 9, end)
            WinRt.invoke("put_MinSeekTime", timeline, 11, 0L)
            WinRt.invoke("put_MaxSeekTime", timeline, 13, if (canSeek) end else 0L)
            WinRt.invoke("put_Position", timeline, 15, ticks(positionSeconds.coerceIn(0.0, durationSeconds.coerceAtLeast(0.0))))
            WinRt.invoke("UpdateTimelineProperties", smtc2, 12, timeline)
        } finally {
            WinRt.release(timeline)
        }
    }

    private companion object {
        const val TAG = "smtc"

        const val SMTC_CLASS = "Windows.Media.SystemMediaTransportControls"
        const val TIMELINE_CLASS = "Windows.Media.SystemMediaTransportControlsTimelineProperties"
        const val STREAM_REFERENCE_CLASS = "Windows.Storage.Streams.RandomAccessStreamReference"

        val IID_INTEROP = WinRt.guid("ddb0472d-c911-4a1f-86d9-dc3d71a95f5a")
        val IID_SMTC = WinRt.guid("99fa3ff4-1742-42a6-902e-087d41f965ec")
        val IID_SMTC2 = WinRt.guid("ea98d2f6-7f3c-4af2-a586-72889808efb1")
        val IID_TIMELINE = WinRt.guid("5125316a-c3a2-475b-8507-93534dc88f15")
        val IID_STREAM_REFERENCE_STATICS = WinRt.guid("857309dc-3fbf-4e7d-986f-ef3b1a07a964")
        val IID_RANDOM_ACCESS_STREAM = WinRt.guid("905a0fe1-bc53-11df-8c49-001e4fc686da")
        val IID_MUSIC_PROPERTIES2 = WinRt.guid("00368462-97d3-44b9-b00f-008afcefaf18")

        /** BSOS_OPTIONS: the stream as it is. */
        const val BSOS_DEFAULT = 0

        /** TypedEventHandler<SystemMediaTransportControls, …>'s instances for the two events. */
        const val TYPED_EVENT_HANDLER = "{9de1c534-6ae1-11e0-84e1-18a905bcc53f}"
        const val SMTC_SIGNATURE = "rc($SMTC_CLASS;{99fa3ff4-1742-42a6-902e-087d41f965ec})"
        val IID_BUTTON_HANDLER = WinRt.guid(
            WinRt.parameterizedIid(
                "pinterface($TYPED_EVENT_HANDLER;$SMTC_SIGNATURE;" +
                    "rc(Windows.Media.SystemMediaTransportControlsButtonPressedEventArgs;{b7f47116-a56f-4dc8-9e11-92031f4a87c2}))",
            ),
        )
        val IID_POSITION_HANDLER = WinRt.guid(
            WinRt.parameterizedIid(
                "pinterface($TYPED_EVENT_HANDLER;$SMTC_SIGNATURE;" +
                    "rc(Windows.Media.PlaybackPositionChangeRequestedEventArgs;{b4493f88-eb28-4961-9c14-335e44f3e125}))",
            ),
        )

        // SystemMediaTransportControlsButton, MediaPlaybackStatus, MediaPlaybackType.
        const val BUTTON_PLAY = 0
        const val BUTTON_PAUSE = 1
        const val BUTTON_STOP = 2
        const val BUTTON_NEXT = 6
        const val BUTTON_PREVIOUS = 7
        const val STATUS_CLOSED = 0
        const val MEDIA_TYPE_MUSIC = 1
        const val MEDIA_TYPE_VIDEO = 2

        /** TimeSpan units (100 ns). */
        const val TICKS_PER_SECOND = 10_000_000.0

        fun ticks(seconds: Double): Long = (seconds * TICKS_PER_SECOND).toLong()

        /** Buffering shows as playing: it plays once it has the data, and the play/pause key then pauses (MediaState.playing). */
        fun statusCode(status: PlaybackStatus): Int = when (status) {
            PlaybackStatus.STOPPED -> 2
            PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING -> 3
            PlaybackStatus.PAUSED -> 4
        }
    }

    /** The shell's stream functions, bound on first use. */
    private object Shell {
        private val shlwapi = SymbolLookup.libraryLookup("shlwapi", Arena.global())
        private val shcore = SymbolLookup.libraryLookup("shcore", Arena.global())

        val shCreateMemStream: MethodHandle = shlwapi.bind("SHCreateMemStream", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        val createRandomAccessStreamOverStream: MethodHandle =
            shcore.bind("CreateRandomAccessStreamOverStream", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
    }
}

/** The rate SMTC gets, at which its clients advance the position: 0 while that stands still. */
internal val MediaState.timelineRate: Double get() = if (positionAdvances) rate else 0.0

/**
 * Whether [next] leaves the timeline as it was sent: clients advance it from the time of its last update, so a change
 * of status or rate needs a new one too. A stall counts, though its status code is playing's.
 */
internal fun MediaState.sameTimeline(next: MediaState): Boolean =
    status == next.status && timelineRate == next.timelineRate && positionSeconds == next.positionSeconds &&
        durationSeconds == next.durationSeconds && canSeek == next.canSeek
