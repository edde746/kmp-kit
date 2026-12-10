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
 * It waits for that answer as long as its patience lasts and sends its link again only when the app hung up without
 * answering, so the app takes each start's link at least once, and twice only when its answer is lost on the way (the
 * link was queued, then writing `ok` failed). The app takes nothing else: a line
 * without the token, longer than [MAX_LINE_BYTES] or unfinished after [READ_TIMEOUT_MILLIS], or whose link isn't of
 * the app's link scheme (the one the app registers with the OS) is refused unanswered. While the app shuts down, a
 * start waits for it to end and is the next app. The OS releases the lock when the process ends, however it ends, so a
 * crashed app holds nothing and the next start writes a new port file over the old one.
 *
 * The listening thread only takes links: it answers `ok` once a link is queued for the app (a link that comes as the
 * app closes isn't queued, and gets no answer: its start tries again and becomes the next app), and the app's
 * [receive]r runs on a thread of its own, so a slow or failing receiver holds up no start. Every failure is logged to
 * the log [claim] was given.
 */
public class SingleInstance private constructor(
    private val directory: Path,
    private val channel: FileChannel,
    private val server: ServerSocket,
    private val token: String,
    private val linkScheme: String,
    private val log: DesktopLog,
) : AutoCloseable {
    private val delivery = worker("single-instance-links")

    /** Guards [stopped] and [closed]: the port file goes before the lock, whichever thread stops and closes. */
    private val lifecycle = Any()
    private var stopped = false
    private var closed = false

    // The delivery thread's state.
    private val pending = mutableListOf<String?>()
    private var receiver: ((String?) -> Unit)? = null

    init {
        Thread(::serve, "single-instance").apply { isDaemon = true; start() }
    }

    /**
     * Hands [receiver] each later start's link, null for a plain start, in the order they came: the ones taken before
     * this call first, the rest as they come, on a thread of the library's, one at a time. What it throws is logged,
     * and the next link still comes. Links taken after [close] are dropped.
     */
    public fun receive(receiver: (String?) -> Unit) {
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

    /** Queues [link] for the receiver; on the listening thread. False once the app closes: nothing will take it. */
    private fun deliver(link: String?): Boolean = delivery.offer { hand(link) }

    /** On the delivery thread. */
    private fun hand(link: String?) {
        val receiver = receiver ?: return run { pending += link }
        try {
            receiver(link)
        } catch (e: Throwable) {
            log.e(TAG, e) { "the app's receiver failed on a later start's link" }
        }
    }

    private fun serve() {
        while (true) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (!server.isClosed) log.e(TAG, e) { "stopped taking later starts: the listening socket failed" }
                return
            }
            try {
                socket.use {
                    // Answered only once queued: a start that hears nothing tries again.
                    if (deliver(linkIn(firstLine(it)))) it.getOutputStream().apply { write("ok\n".toByteArray()); flush() }
                }
            } catch (e: IOException) {
                log.w(TAG) { "took no link from a later start: ${e.message}" }
            }
        }
    }

    /** The link a start's [line] carries, null for a plain start; refused unless it begins with this app's token. */
    private fun linkIn(line: String): String? {
        if (!MessageDigest.isEqual(line.substringBefore(' ').toByteArray(), token.toByteArray())) throw IOException("it sent no token or a wrong one")
        val link = line.substringAfter(' ', missingDelimiterValue = "").ifEmpty { return null }
        if (!link.startsWith(linkScheme, ignoreCase = true)) throw IOException("its link isn't a $linkScheme link")
        return link
    }

    /** The running app as its port file names it. */
    private class Running(val port: Int, val token: String, val pid: Long)

    /** The app has a start's link but hasn't answered: it may still take it, so the start doesn't send it again. */
    private class Unanswered(cause: SocketTimeoutException) : IOException("it has the link but didn't answer", cause)

    public companion object {
        private const val LOCK_FILE = "instance.lock"
        private const val PORT_FILE = "instance.port"
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val TAG = "SingleInstance"
        private const val NEWLINE: Byte = 10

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
         * @param linkScheme the scheme of the links the app takes (`example:`), compared without regard to case.
         * @param log where the app's instance logs what it refuses and what fails.
         * @throws IOException when another app holds [directory] but hasn't answered within [patience], or this
         *   process got the lock but couldn't listen (nothing is left held then).
         */
        public fun claim(
            directory: Path,
            link: String?,
            appName: String,
            linkScheme: String,
            patience: Duration = 20.seconds,
            log: DesktopLog = DesktopLog.SystemLogger,
        ): SingleInstance? {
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
                if (locked) return listen(directory, channel, linkScheme, log)
                channel.close()
                try {
                    if (send(running(directory.resolve(PORT_FILE)), link, deadline, log)) return null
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
        private fun listen(directory: Path, channel: FileChannel, linkScheme: String, log: DesktopLog): SingleInstance {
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
                return SingleInstance(directory, channel, server, token, linkScheme, log)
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
         * [Unanswered] when it has the link but hasn't answered by [deadline].
         */
        private fun send(running: Running, link: String?, deadline: TimeMark, log: DesktopLog): Boolean {
            if (isWindows) WindowsForeground.allow(running.pid, log)
            return Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), running.port), 1_000)
                socket.getOutputStream().apply { write("${running.token} ${link.orEmpty()}\n".toByteArray()); flush() }
                socket.soTimeout = (-deadline.elapsedNow()).inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                try {
                    socket.getInputStream().bufferedReader().readLine() == "ok"
                } catch (e: SocketTimeoutException) {
                    throw Unanswered(e)
                }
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
