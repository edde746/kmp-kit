package dev.edde746.desktop.discord

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.d
import dev.edde746.desktop.e
import dev.edde746.desktop.i
import dev.edde746.desktop.w
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The JSON an app sends Discord over its local RPC, and how it reads Discord's answers: the app's codec, deliberately.
 * The activity's fields and wording are the app's, and this library carries no JSON library of its own; the app's
 * choice of one writes and reads these few messages. [DiscordPresence] keeps the connection and the frames.
 */
public interface DiscordMessages<A : Any> {
    /** The handshake's JSON: the protocol version and the Discord application's id (`{"v":1,"client_id":"…"}`). */
    public fun handshake(): String

    /**
     * The command that shows [activity] for the process [pid] (Discord takes the activity down when it exits), or
     * takes it down when null. [nonce] tells the answer apart; it is unique on the connection.
     */
    public fun setActivity(activity: A?, pid: Long, nonce: String): String

    /** Discord's frame [payload] is its READY event, the answer to a handshake it accepted. */
    public fun isReady(payload: String): Boolean

    /** Discord's frame [payload] as a log line when it reports an error; null for anything else. */
    public fun errorOf(payload: String): String?
}

/**
 * Discord's Rich Presence on Windows and Linux: the connection to the Discord app runs on a thread of its own, started
 * at the first activity, so nothing the app's main thread does waits for Discord. Only the newest activity counts:
 * while one is being sent or waits its turn, later ones replace it; one [equivalent] to what Discord shows isn't sent.
 *
 * Discord takes at most 5 activity updates in 20 s and drops the rest, which could leave a stale activity up: updates
 * go out at most 5 in any 20 s and at least 1 s apart (a seek bar being dragged sends one a second), each the newest
 * activity when its turn comes. Taking the activity down doesn't wait for its turn: it is sent at once, best effort
 * (Discord may drop it), and the connection closes right after, which takes the activity down in any case.
 *
 * While there is an activity to show, the thread stays connected: when Discord isn't running (or [open] finds no
 * endpoint it answers on) it tries again every 15 s, and when Discord quits it notices within a second and connects
 * again, sending the activity anew. Without one it takes the activity down and disconnects. Each kind of failure is
 * logged once to [log] until the next connection, so Discord missing for hours writes one line.
 *
 * What [messages] or [open], or the pipe it opened, throw is the app's failure: logged as an error, the connection is
 * dropped, and that activity isn't tried again; the next one published is. A pipe is closed however its handshake
 * ends unless the connection took it, and the thread's state is cleared however it ends (a pipe that fails to close is
 * logged), so the next [publish] starts a new one.
 *
 * @param messages what the connection says, as the app's Discord application ([DiscordMessages.handshake]).
 * @param open the first endpoint Discord answers on: this computer's Discord ([openDiscordPipe] on
 *   [discordEndpoints]) by default.
 * @param equivalent whether two activities show the same to the user (an activity whose times drifted by a second
 *   shows the same), so the second isn't sent.
 */
public class DiscordPresence<A : Any> internal constructor(
    private val messages: DiscordMessages<A>,
    private val open: () -> DiscordPipe?,
    private val equivalent: (A, A) -> Boolean,
    private val log: DesktopLog,
    private val retry: Duration,
    private val poll: Duration,
    private val answerTimeout: Duration,
    private val limit: UpdateLimit,
    private val pid: Long,
) : AutoCloseable {
    public constructor(
        messages: DiscordMessages<A>,
        open: () -> DiscordPipe? = ::openLocalDiscord,
        equivalent: (A, A) -> Boolean = { a, b -> a == b },
        log: DesktopLog = DesktopLog.SystemLogger,
    ) : this(messages, open, equivalent, log, 15.seconds, 1.seconds, 5.seconds, UpdateLimit.DISCORD, ProcessHandle.current().pid())

    @Volatile private var wanted: A? = null

    @Volatile private var closed = false

    /** Wakes the thread when [wanted] changes or the app closes. */
    private val wake = ArrayBlockingQueue<Unit>(1)
    private var thread: Thread? = null

    /** When the last updates went out ([System.nanoTime]), oldest first: the thread's. */
    private val sent = ArrayDeque<Long>()

    /** Shows [activity] on the user's Discord profile in place of the last one; null takes it down. Never blocks. */
    public fun publish(activity: A?) {
        wanted = activity
        synchronized(this) {
            if (thread == null && activity != null && !closed) {
                thread = Thread(::run, "discord-presence").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        wake.offer(Unit)
    }

    /** The app closes: the thread disconnects, and Discord takes the activity down with the connection. */
    override fun close() {
        closed = true
        wanted = null
        wake.offer(Unit)
    }

    private fun run() {
        var connection: Connection? = null
        var logged: String? = null
        // The activity the app's codec failed on: not tried again.
        var refused: A? = null
        fun note(problem: String) {
            if (problem != logged) log.i(TAG) { problem }
            logged = problem
        }
        try {
            while (!closed) {
                val target = wanted
                try {
                    if (target == null || target === refused) {
                        connection?.let {
                            connection = null
                            it.end()
                        }
                        wake.take()
                        continue
                    }
                    val live = connection ?: when (val opened = connect()) {
                        is Connected -> opened.connection.also {
                            connection = it
                            if (logged != null) log.i(TAG) { "connected to Discord" }
                            logged = null
                        }
                        is Failed -> {
                            note(opened.problem)
                            wake.poll(retry.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                            continue
                        }
                    }
                    val shown = live.shown
                    val wait = if (shown != null && equivalent(target, shown)) poll else turnIn()
                    if (wait == Duration.ZERO) {
                        live.show(target)
                        sent.addLast(System.nanoTime())
                    }
                    wake.poll(if (wait == Duration.ZERO) poll.inWholeMilliseconds else minOf(wait, poll).inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    live.drain()
                } catch (e: IOException) {
                    note("the connection to Discord ended: ${e.message}")
                    connection?.let { closeQuietly(it.pipe) }
                    connection = null
                } catch (e: Throwable) {
                    if (e is VirtualMachineError) throw e
                    log.e(TAG, e) { "the app's Discord messages or endpoint failed: the activity isn't shown" }
                    connection?.let { closeQuietly(it.pipe) }
                    connection = null
                    refused = target
                }
            }
        } finally {
            try {
                connection?.let { closeQuietly(it.pipe) }
            } finally {
                synchronized(this) { thread = null }
            }
        }
    }

    /** Closes [pipe]; the app's pipe failing to is logged. */
    private fun closeQuietly(pipe: DiscordPipe) {
        try {
            pipe.close()
        } catch (e: Exception) {
            log.w(TAG, e) { "the pipe to Discord didn't close" }
        }
    }

    /** How long until the next update may go out: [Duration.ZERO] now. */
    private fun turnIn(): Duration {
        val now = System.nanoTime()
        while (sent.isNotEmpty() && now - sent.first() >= limit.window.inWholeNanoseconds) sent.removeFirst()
        val spaced = sent.lastOrNull()?.let { it + limit.spacing.inWholeNanoseconds - now } ?: 0L
        val windowed = if (sent.size >= limit.updates) sent.first() + limit.window.inWholeNanoseconds - now else 0L
        return maxOf(spaced, windowed, 0L).let { if (it == 0L) Duration.ZERO else (it / 1_000_000 + 1).milliseconds }
    }

    private sealed interface Opened<out C>

    private class Connected<C>(val connection: C) : Opened<C>

    private class Failed(val problem: String) : Opened<Nothing>

    /** A pipe to Discord, after its handshake: READY within [answerTimeout], or a failure saying why not. */
    private fun connect(): Opened<Connection> {
        val pipe = open() ?: return Failed("Discord isn't running (no IPC endpoint answers)")
        // Closed here unless the connection takes it, whatever the handshake throws.
        var taken = false
        try {
            val connection = Connection(pipe)
            pipe.write(DiscordFrame(DiscordFrame.OP_HANDSHAKE, messages.handshake()).encode())
            val deadline = System.nanoTime() + answerTimeout.inWholeNanoseconds
            while (!connection.awaitReady()) {
                if (System.nanoTime() > deadline) throw IOException("Discord didn't answer the handshake within $answerTimeout")
                Thread.sleep(HANDSHAKE_POLL_MILLIS)
            }
            taken = true
            return Connected(connection)
        } catch (e: IOException) {
            return Failed("Discord refused the connection: ${e.message}")
        } finally {
            if (!taken) closeQuietly(pipe)
        }
    }

    /** One connection to Discord and what it shows of this app. */
    private inner class Connection(val pipe: DiscordPipe) {
        private val reader = DiscordFrameReader()
        private val buffer = ByteArray(READ_BYTES)
        private var nonce = 0L
        private var ready = false

        /** The activity Discord was last sent, or null. */
        var shown: A? = null
            private set

        fun show(activity: A?) {
            pipe.write(DiscordFrame(DiscordFrame.OP_FRAME, messages.setActivity(activity, pid, (++nonce).toString())).encode())
            shown = activity
        }

        /** Reads what Discord sent: true once its READY has come. */
        fun awaitReady(): Boolean {
            drain()
            return ready
        }

        /** Handles what Discord sent: answers its pings, logs its errors; throws [IOException] once it has closed. */
        fun drain() {
            while (true) {
                val count = pipe.read(buffer)
                if (count == 0) return
                for (frame in reader.add(buffer, count)) {
                    when (frame.op) {
                        DiscordFrame.OP_PING -> pipe.write(DiscordFrame(DiscordFrame.OP_PONG, frame.json).encode())
                        DiscordFrame.OP_CLOSE -> throw IOException(messages.errorOf(frame.json) ?: "Discord closed it")
                        DiscordFrame.OP_FRAME -> when {
                            messages.isReady(frame.json) -> ready = true
                            else -> messages.errorOf(frame.json)?.let { error -> log.w(TAG) { "Discord refused an update: $error" } }
                        }
                    }
                }
            }
        }

        /** Takes the activity down, then disconnects; a Discord already gone takes it down itself. */
        fun end() {
            try {
                if (shown != null) show(null)
            } catch (e: IOException) {
                log.d(TAG) { "Discord had gone before the activity was taken down: ${e.message}" }
            } finally {
                closeQuietly(pipe)
            }
        }
    }

    private companion object {
        const val TAG = "DiscordPresence"
        const val READ_BYTES = 8192
        const val HANDSHAKE_POLL_MILLIS = 20L
    }
}

/** At most [updates] activity updates in any [window], each at least [spacing] after the last. */
internal class UpdateLimit(val updates: Int, val window: Duration, val spacing: Duration) {
    companion object {
        /** Discord's own limit, 5 updates in 20 s, and a second between two. */
        val DISCORD = UpdateLimit(5, 20.seconds, 1.seconds)
    }
}

/** This computer's Discord: the first of its endpoints that answers. */
private fun openLocalDiscord(): DiscordPipe? {
    val windows = System.getProperty("os.name").startsWith("Windows")
    return openDiscordPipe(windows, discordEndpoints(windows, System.getenv()))
}
