package dev.edde746.desktop

import dev.edde746.desktop.windows.WindowsForeground
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val isWindows = System.getProperty("os.name").startsWith("Windows")

/**
 * One app per data directory. The first start on a directory locks `instance.lock` there and listens on a loopback
 * port it writes to `instance.port`, with a random token and its process id (a file only its user can read). A later
 * start, such as the one the OS makes for a link while the app runs, sends that app the token and its link (the token
 * alone for a plain start, which brings the window forward) and exits once the app answers `ok`; on Windows it first
 * lets the app's process take the foreground, which Windows otherwise keeps from a process the user didn't just start.
 * Under Wayland it sends the activation token the desktop started it with along ([LaterStart.activationToken]), which
 * the app raises its window with.
 * The app takes each start's link at least once, and twice only when it hung up while answering. It refuses unanswered
 * a line without the token, longer than [MAX_LINE_BYTES] or unfinished after [READ_TIMEOUT_MILLIS], or whose link isn't
 * of one of the app's link schemes.
 *
 * While the app shuts down it queues no links, and a start waits for it to end and is the next app. The OS releases the
 * lock when the process ends, however it ends, so a crashed app holds nothing.
 *
 * The app's receiver ([receiveStarts]) runs on a thread of its own, so a slow or failing one holds up no start. Every failure is logged
 * to the log [claim] was given.
 */
public class SingleInstance private constructor(
    private val directory: Path,
    private val channel: FileChannel,
    private val server: ServerSocket,
    private val token: String,
    private val linkSchemes: Collection<String>,
    private val log: DesktopLog,
) : AutoCloseable {
    private val delivery = worker("single-instance-links")

    /** Guards [stopped] and [closed]: the port file goes before the lock, whichever thread stops and closes. */
    private val lifecycle = Any()
    private var stopped = false
    private var closed = false

    // The delivery thread's state.
    private val pending = mutableListOf<LaterStart>()
    private var receiver: ((LaterStart) -> Unit)? = null

    init {
        Thread(::serve, "single-instance").apply { isDaemon = true; start() }
    }

    /**
     * A start of the app while it runs: its [link], null for a plain start, and the [activationToken]
     * (xdg-activation-v1) a Wayland desktop started it with, null without one. A Wayland window comes to the front only
     * with such a token (compose-dcomp's `bringToFront(activationToken)`), which works once and for a short time.
     */
    public class LaterStart internal constructor(public val link: String?, public val activationToken: String?)

    /** [receiveStarts], for an app that needs only each start's link, null for a plain start. */
    public fun receive(receiver: (String?) -> Unit): Unit = receiveStarts { receiver(it.link) }

    /**
     * Hands [receiver] each later start, in the order they came: the ones taken before this call first, the rest as
     * they come, on a thread of the library's, one at a time. What it throws is logged, and the next start still comes.
     * Starts taken after [close] are dropped.
     */
    public fun receiveStarts(receiver: (LaterStart) -> Unit) {
        delivery.offer {
            this.receiver = receiver
            val earlier = pending.toList()
            pending.clear()
            earlier.forEach(::hand)
        }
    }

    /**
     * Stops taking links (the app is shutting down): a start from now on waits until [close], then is the next app. A
     * second call changes nothing.
     */
    public fun stop(): Unit = synchronized(lifecycle) {
        if (stopped) return
        stopped = true
        try {
            server.close()
        } finally {
            // Before the lock is let go, which close does only after this: the port file is still this app's.
            Files.deleteIfExists(directory.resolve(PORT_FILE))
        }
    }

    /**
     * Gives the directory up once the app has let go of it (its database closed): the next start is its app. The lock
     * goes whatever fails before it, and only after a [stop] on another thread has removed the port file; a second
     * call changes nothing, so it never removes a later app's port file.
     */
    override fun close(): Unit = synchronized(lifecycle) {
        if (closed) return
        closed = true
        try {
            stop()
        } finally {
            delivery.shutdown()
            channel.close()
        }
    }

    /** Queues [start] for the receiver; on the listening thread. False once the app closes: nothing will take it. */
    private fun deliver(start: LaterStart): Boolean = delivery.offer { hand(start) }

    /** On the delivery thread. */
    private fun hand(start: LaterStart) {
        val receiver = receiver ?: return run { pending += start }
        try {
            receiver(start)
        } catch (e: Throwable) {
            log.e(TAG, e) { "the app's receiver failed on a later start" }
        }
    }

    private fun serve() = server.acceptUntilClosed(log) { socket ->
        // Answered only once queued: a start that hears nothing tries again.
        if (deliver(startIn(firstLine(socket)))) socket.getOutputStream().apply { write("ok\n".toByteArray()); flush() }
    }

    /** The start a [line] tells of; refused unless it begins with this app's token. */
    private fun startIn(line: String): LaterStart {
        if (!MessageDigest.isEqual(line.substringBefore(' ').toByteArray(), token.toByteArray())) throw IOException("it sent no token or a wrong one")
        var rest = line.substringAfter(' ', missingDelimiterValue = "")
        var activationToken: String? = null
        if (rest.startsWith(ACTIVATION)) {
            activationToken = rest.substringBefore(' ').removePrefix(ACTIVATION)
            rest = rest.substringAfter(' ', missingDelimiterValue = "")
        }
        val link = rest.ifEmpty { null }
        if (link != null && linkSchemes.none { link.startsWith(it, ignoreCase = true) }) throw IOException("its link isn't one of the app's (${linkSchemes.joinToString()})")
        return LaterStart(link, activationToken)
    }

    /** The running app as its port file names it. */
    private class Running(val port: Int, val token: String, val pid: Long)

    /** The app has a start's link but hasn't answered: it may still take it, so the start doesn't send it again. */
    private class Unanswered(cause: SocketTimeoutException) : IOException("it has the link but didn't answer", cause)

    public companion object {
        private const val LOCK_FILE = "instance.lock"
        private const val PORT_FILE = "instance.port"
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val NEWLINE: Byte = 10

        /** Goes before a start's activation token, between the app's token and the link. No link scheme has a `=`. */
        private const val ACTIVATION = "activation="

        /**
         * The longest line the app reads: the token and more than any link the OS can pass a start (Windows' command
         * line is 32 767 characters, a Linux argument 128 KiB).
         */
        private const val MAX_LINE_BYTES = 256 * 1024

        /**
         * Makes this process [directory]'s app and returns it, or sends [link] to the app running there and returns
         * null. Until one of the two happens it tries again: the port file can still be the last app's while the
         * running one starts, and an app shutting down takes no links. It doesn't once the running app has the link,
         * since that app may take it however late it answers: it waits for the answer instead.
         *
         * @param appName the app's name as the user knows it, which a failure's message names.
         * @param linkSchemes the schemes of the links the app takes (`example:`), compared without regard to case.
         * @param log where the app's instance logs what it refuses and what fails.
         * @throws IOException when another app holds [directory] but hasn't answered within [patience], or this
         *   process got the lock but couldn't listen (nothing is left held then).
         */
        public fun claim(
            directory: Path,
            link: String?,
            appName: String,
            linkSchemes: Collection<String>,
            patience: Duration = 20.seconds,
            log: DesktopLog = DesktopLog.SystemLogger,
        ): SingleInstance? = claim(directory, link, appName, linkSchemes, patience, log, System.getenv("XDG_ACTIVATION_TOKEN"))

        /** [claim] for an app with one [linkScheme]. */
        public fun claim(
            directory: Path,
            link: String?,
            appName: String,
            linkScheme: String,
            patience: Duration = 20.seconds,
            log: DesktopLog = DesktopLog.SystemLogger,
        ): SingleInstance? = claim(directory, link, appName, listOf(linkScheme), patience, log)

        /** [claim] of a start the desktop gave [activationToken]. */
        internal fun claim(
            directory: Path,
            link: String?,
            appName: String,
            linkSchemes: Collection<String>,
            patience: Duration,
            log: DesktopLog,
            activationToken: String?,
        ): SingleInstance? {
            // The line's own separators can't be told from the token's: one with white space (none known) isn't sent.
            val activation = activationToken?.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
            Files.createDirectories(directory)
            val deadline = TimeSource.Monotonic.markNow() + patience
            var failure: IOException? = null
            while (true) {
                val channel = FileChannel.open(directory.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                val locked = try {
                    channel.tryLock() != null
                } catch (e: OverlappingFileLockException) {
                    // An app in this JVM holds it.
                    false
                } catch (e: IOException) {
                    channel.close()
                    throw e
                }
                if (locked) return listen(directory, channel, linkSchemes.toList(), log)
                channel.close()
                try {
                    if (send(running(directory.resolve(PORT_FILE)), link, activation, deadline, log)) return null
                } catch (e: IOException) {
                    failure = e
                }
                if (failure is Unanswered || deadline.hasPassedNow()) throw IOException("$appName is running on $directory but didn't answer within $patience", failure)
                Thread.sleep(100)
            }
        }

        /**
         * The app on [channel], whose lock this process holds: listening, its port, token and process in the port file.
         * A failure on the way lets go of the socket and the lock.
         */
        private fun listen(directory: Path, channel: FileChannel, linkSchemes: Collection<String>, log: DesktopLog): SingleInstance {
            var server: ServerSocket? = null
            try {
                server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
                val token = HexFormat.of().formatHex(ByteArray(16).also(SecureRandom()::nextBytes))
                val temporary = directory.resolve("$PORT_FILE.tmp")
                Files.deleteIfExists(temporary)
                // Readable by this user alone (on Windows the profile's folders are already).
                if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
                    Files.createFile(temporary, PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
                }
                Files.writeString(temporary, "${server.localPort} $token ${ProcessHandle.current().pid()}\n")
                Files.move(temporary, directory.resolve(PORT_FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return SingleInstance(directory, channel, server, token, linkSchemes, log)
            } catch (e: Throwable) {
                try {
                    server?.close()
                } finally {
                    channel.close()
                }
                throw e
            }
        }

        /**
         * True once the app [running] has taken [link] (answered `ok`), false when it hung up without taking it;
         * [Unanswered] when it has the link but hasn't answered by [deadline]. An app of an earlier version hangs up on
         * a line with an activation token, taking nothing: it gets the link alone then.
         */
        private fun send(running: Running, link: String?, activationToken: String?, deadline: TimeMark, log: DesktopLog): Boolean {
            if (isWindows) WindowsForeground.allow(running.pid, log)
            val line = "${running.token} ${link.orEmpty()}"
            val activating = activationToken?.let { "${running.token} $ACTIVATION$it ${link.orEmpty()}" }
            return activating != null && send(running.port, activating, deadline) || send(running.port, line, deadline)
        }

        private fun send(port: Int, line: String, deadline: TimeMark): Boolean =
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1_000)
                socket.getOutputStream().apply { write("$line\n".toByteArray()); flush() }
                socket.soTimeout = (-deadline.elapsedNow()).inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                try {
                    socket.getInputStream().bufferedReader().readLine() == "ok"
                } catch (e: SocketTimeoutException) {
                    throw Unanswered(e)
                }
            }

        private fun running(file: Path): Running {
            val fields = Files.readString(file).trim().split(' ')
            val port = fields.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..65535 }
            val pid = fields.getOrNull(2)?.toLongOrNull()
            if (fields.size != 3 || port == null || fields[1].isEmpty() || pid == null) throw IOException("$file holds no port, token and process")
            return Running(port, fields[1], pid)
        }

        /**
         * The first line [socket] sends, without its end; refused past [MAX_LINE_BYTES] or [READ_TIMEOUT_MILLIS] after
         * it connected, so a start that never finishes its line holds up the ones after it for that long at most.
         */
        private fun firstLine(socket: Socket): String {
            val deadline = TimeSource.Monotonic.markNow() + READ_TIMEOUT_MILLIS.milliseconds
            val input = socket.getInputStream()
            val line = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            while (true) {
                val left = -deadline.elapsedNow()
                if (!left.isPositive()) throw IOException("it didn't send its line within $READ_TIMEOUT_MILLIS ms")
                socket.soTimeout = left.inWholeMilliseconds.toInt().coerceAtLeast(1)
                val read = input.read(chunk)
                if (read == -1) throw IOException("the start hung up before sending its link")
                var end = 0
                while (end < read && chunk[end] != NEWLINE) end++
                line.write(chunk, 0, end)
                if (line.size() > MAX_LINE_BYTES) throw IOException("its line is longer than $MAX_LINE_BYTES bytes")
                if (end < read) return line.toString(Charsets.UTF_8)
            }
        }
    }
}

private const val TAG = "SingleInstance"

/**
 * Hands each connection to [handle], one at a time, and closes it after; returns once this socket is closed. A failed
 * accept (the process out of file descriptors) is tried again after [pause]: the starts wait in the socket's backlog.
 */
internal fun ServerSocket.acceptUntilClosed(log: DesktopLog, pause: Duration = 1.seconds, handle: (Socket) -> Unit) {
    while (true) {
        val socket = try {
            accept()
        } catch (e: IOException) {
            if (isClosed) return
            log.e(TAG, e) { "couldn't take a later start: trying again in $pause" }
            Thread.sleep(pause.inWholeMilliseconds)
            continue
        }
        try {
            socket.use(handle)
        } catch (e: IOException) {
            log.w(TAG) { "took no link from a later start: ${e.message}" }
        }
    }
}
