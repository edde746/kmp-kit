package dev.edde746.desktop

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SingleInstanceTest {
    private val directory = Files.createTempDirectory("single-instance").resolve("data")
    private val opened = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeEverything() = opened.asReversed().forEach { it.close() }

    private fun claim(link: String?, patience: Duration = 20.seconds, activationToken: String? = null): SingleInstance? =
        SingleInstance.claim(directory, link, appName = "Example", linkSchemes = listOf("example:", "sample:"), patience, { _, _, _, _ -> }, activationToken)

    private fun app(link: String? = null): SingleInstance = assertNotNull(claim(link)).also { opened += it }

    /** The links the app's receiver gets, as they come (Optional-free: a plain start is ""). */
    private fun SingleInstance.received(): LinkedBlockingQueue<String> = LinkedBlockingQueue<String>().also { queue -> receive { queue += it.orEmpty() } }

    private fun LinkedBlockingQueue<String>.next(): String = assertNotNull(poll(5, TimeUnit.SECONDS), "a link within 5 s")

    private fun LinkedBlockingQueue<String>.none() = assertNull(poll(300, TimeUnit.MILLISECONDS), "no further link")

    private fun leftPortFile() {
        Files.createDirectories(directory)
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        Files.writeString(directory.resolve("instance.port"), "$closedPort ${"0".repeat(32)} 1\n")
    }

    /** Whether another process could lock the directory now: no app holds it. */
    private fun free(): Boolean = FileChannel.open(directory.resolve("instance.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { it.tryLock() != null }

    /**
     * Sends [line] to the running app as any local process could (with the port file's token when [withToken]): the
     * app's answer, null when it hung up without one.
     */
    private fun connect(line: String, withToken: Boolean): String? {
        val fields = Files.readString(directory.resolve("instance.port")).trim().split(' ')
        val sent = if (withToken) "${fields.getOrElse(1) { "" }} $line" else line
        return Socket(InetAddress.getLoopbackAddress(), fields[0].toInt()).use { socket ->
            socket.soTimeout = 10_000
            try {
                socket.getOutputStream().apply { write("$sent\n".toByteArray()); flush() }
                socket.getInputStream().bufferedReader().readLine()
            } catch (e: SocketException) {
                null // The app closed the connection before reading all of it.
            }
        }
    }

    @Test
    fun aLaterStartHandsItsLinkToTheRunningAppAndStepsAside() {
        val received = app().received()
        assertNull(claim("example://host.example/manifest.json"))
        assertNull(claim(link = null))
        assertEquals("example://host.example/manifest.json", received.next())
        assertEquals("", received.next(), "a plain start")
    }

    @Test
    fun theAppTakesLinksOfEachOfItsSchemes() {
        val received = app().received()
        assertNull(claim("example:///board"))
        assertNull(claim("Sample:///board"))
        assertEquals("example:///board", received.next())
        assertEquals("Sample:///board", received.next())
    }

    @Test
    fun aLaterStartBringsTheActivationTokenTheDesktopGaveIt() {
        val starts = LinkedBlockingQueue<SingleInstance.LaterStart>()
        app().receiveStarts { starts += it }
        assertNull(claim("example:///board", activationToken = "token-1"))
        assertNull(claim(link = null, activationToken = "token-2"))
        assertNull(claim("example:///library"))
        val received = List(3) { assertNotNull(starts.poll(5, TimeUnit.SECONDS)) }
        assertEquals(listOf("example:///board" to "token-1", null to "token-2", "example:///library" to null), received.map { it.link to it.activationToken })
    }

    /** During an update the running app can be an earlier version, which takes a link right after its token alone. */
    @Test
    fun anAppOfAnEarlierVersionGetsTheLinkWithoutTheActivationToken() {
        Files.createDirectories(directory)
        FileChannel.open(directory.resolve("instance.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).also { opened += it }.lock()
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).also { opened += it }
        val token = "0".repeat(32)
        Files.writeString(directory.resolve("instance.port"), "${server.localPort} $token 1\n")
        val taken = LinkedBlockingQueue<String>()
        thread(isDaemon = true) {
            server.acceptUntilClosed({ _, _, _, _ -> }) { socket ->
                val line = socket.getInputStream().bufferedReader().readLine()
                if (!line.startsWith("$token example:")) throw IOException("its link isn't a example: link")
                taken += line.substringAfter(' ')
                socket.getOutputStream().write("ok\n".toByteArray())
            }
        }
        assertNull(claim("example:///board", activationToken = "token-1"))
        assertEquals("example:///board", taken.next())
        taken.none()
    }

    @Test
    fun linksThatComeBeforeTheAppListensWaitForIt() {
        val app = app()
        assertNull(claim("example:///board"))
        assertEquals("example:///board", app.received().next())
    }

    @Test
    fun aStartWhileTheAppShutsDownWaitsAndIsTheNextApp() {
        val app = app()
        app.stop()
        val next = CompletableFuture.supplyAsync { claim("example:///library")?.also { opened += it } }
        Thread.sleep(500)
        assertFalse(next.isDone, "the start waits while the old app holds the directory")
        app.close()
        val received = assertNotNull(next.get(10, TimeUnit.SECONDS), "the start is the next app").received()
        assertNull(claim("example:///board"))
        assertEquals("example:///board", received.next())
    }

    @Test
    fun aPortFileACrashLeftBehindDoesNotStopTheNextStart() {
        leftPortFile()
        val received = app().received()
        assertNull(claim("example:///board"))
        assertEquals("example:///board", received.next())
    }

    @Test
    fun aStartFailsLoudlyNamingTheAppWhenTheAppHoldingTheDirectoryNeverAnswers() {
        leftPortFile()
        // An app that locked the directory and hung before it listened.
        FileChannel.open(directory.resolve("instance.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).also { opened += it }.lock()
        val failure = assertFailsWith<IOException> { claim("example:///board", patience = 500.milliseconds) }
        assertEquals("Example is running on $directory but didn't answer within 500ms", failure.message)
    }

    @Test
    fun theAppTakesNothingFromAProcessWithoutItsToken() {
        val received = app().received()
        assertNull(connect("example://evil.example/manifest.json", withToken = false), "no answer without the token")
        assertNull(claim("example:///board"))
        assertEquals("example:///board", received.next())
        received.none()
    }

    @Test
    fun theAppTakesOnlyALinkOfItsSchemeAndOnlyOfALengthTheOsCanPass() {
        val received = app().received()
        // A link of a scheme the app doesn't register with the OS.
        assertNull(connect("other://invite?code=K7MQ2X", withToken = true))
        assertNull(connect("example://host.example/" + "a".repeat(300 * 1024) + "/manifest.json", withToken = true))
        assertNull(claim(link = null))
        assertEquals("", received.next())
        received.none()
    }

    @Test
    fun aStartThatNeverFinishesItsLineHoldsUpTheNextOnesForAMomentOnly() {
        val received = app().received()
        val port = Files.readString(directory.resolve("instance.port")).trim().split(' ')[0].toInt()
        val stalled = Socket(InetAddress.getLoopbackAddress(), port).also { opened += it }
        val hungUp = CompletableFuture<Unit>()
        thread(isDaemon = true) {
            try {
                // One byte at a time, each well within a read's timeout, never the line's end.
                while (true) {
                    stalled.getOutputStream().apply { write('a'.code); flush() }
                    Thread.sleep(500)
                }
            } catch (e: IOException) {
                hungUp.complete(Unit)
            }
        }
        assertNull(claim("example:///board", patience = 10.seconds))
        assertEquals("example:///board", received.next())
        hungUp.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun anAppThatTakesALinkLateTakesItOnce() {
        val received = app().received()
        // A start whose line never comes holds the app's listening thread for its read timeout (5 s), past the next
        // start's patience: a start that stopped waiting for its answer must not send the link again.
        val port = Files.readString(directory.resolve("instance.port")).trim().split(' ')[0].toInt()
        Socket(InetAddress.getLoopbackAddress(), port).also { opened += it }
        assertFailsWith<IOException> { claim("example:///board", patience = 2.seconds) }
        assertNull(claim(link = null))
        assertEquals("example:///board", received.next())
        assertEquals("", received.next())
        received.none()
    }

    @Test
    fun aReceiverThatFailsNeitherStopsTheAppTakingStartsNorLosesTheNextLinks() {
        val received = LinkedBlockingQueue<String>()
        app().receive { link ->
            if (link == "example:///fail") throw AssertionError("the app's receiver")
            received += link.orEmpty()
        }
        assertNull(claim("example:///fail"))
        assertNull(claim("example:///board"))
        assertEquals("example:///board", received.next())
    }

    @Test
    fun aSlowReceiverHoldsUpNoStart() {
        val release = CompletableFuture<Unit>()
        val received = LinkedBlockingQueue<String>()
        app().receive { link ->
            release.get(10, TimeUnit.SECONDS)
            received += link.orEmpty()
        }
        assertNull(claim("example:///first", patience = 2.seconds))
        assertNull(claim("example:///second", patience = 2.seconds), "answered while the receiver still works on the first")
        release.complete(Unit)
        assertEquals("example:///first", received.next())
        assertEquals("example:///second", received.next())
    }

    @Test
    fun closingTwiceLeavesALaterAppsPortFile() {
        val first = app()
        first.close()
        app()
        val portFile = Files.readString(directory.resolve("instance.port"))
        first.close()
        first.stop()
        assertEquals(portFile, Files.readString(directory.resolve("instance.port")), "the later app's port file is still there")
        assertNull(claim("example:///board"), "and the later app still takes starts")
    }

    @Test
    fun closeLetsGoOfTheDirectoryWhenThePortFileCantBeRemoved() {
        val app = app()
        // Something made the port file a folder with a file in it: it can't be deleted.
        Files.delete(directory.resolve("instance.port"))
        Files.createDirectories(directory.resolve("instance.port").resolve("left"))
        assertFailsWith<IOException> { app.close() }
        assertTrue(free(), "the lock is gone anyway")
    }

    @Test
    fun aLinkThatComesAsTheAppClosesGetsNoAnswerSoItsStartTriesAgain() {
        val app = app()
        val fields = Files.readString(directory.resolve("instance.port")).trim().split(' ')
        Socket(InetAddress.getLoopbackAddress(), fields[0].toInt()).use { socket ->
            socket.soTimeout = 10_000
            // The app has taken the connection and waits for its line as it closes.
            Thread.sleep(200)
            app.close()
            val answer = try {
                socket.getOutputStream().apply { write("${fields[1]} example:///late\n".toByteArray()); flush() }
                socket.getInputStream().bufferedReader().readLine()
            } catch (e: SocketException) {
                null
            }
            assertNull(answer, "no ok for a link nothing will take")
        }
    }

    @Test
    fun stopAndCloseOnTwoThreadsNeverRemoveTheNextAppsPortFile() {
        repeat(30) {
            val first = assertNotNull(claim(null))
            val stopping = thread { first.stop() }
            first.close()
            // The next app, as soon as the lock is free.
            val next = assertNotNull(claim(null))
            stopping.join()
            try {
                assertTrue(Files.exists(directory.resolve("instance.port")), "the next app's port file is there")
            } finally {
                next.close()
            }
        }
    }

    @Test
    fun aStartThatCantListenHoldsNothing() {
        // The port file can't be written: a folder with a file in it is in its place.
        Files.createDirectories(directory.resolve("instance.port").resolve("left"))
        assertFailsWith<IOException> { claim("example:///board", patience = 500.milliseconds) }
        assertTrue(free(), "the lock it took is gone")
    }

    @Test
    fun anAppInAnotherProcessTakesTheLinksAndLeavesTheDirectoryAsItEnds() {
        val java = ProcessHandle.current().info().command().orElseThrow()
        val other = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), SingleInstanceHolder::class.java.name, directory.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        try {
            val lines = other.inputReader()
            assertEquals("claimed", lines.readLine())
            assertFalse(free(), "its lock is held")
            assertNull(claim("example:///board"))
            assertEquals("link example:///board", lines.readLine())
            // Killed, as a crash ends it: nothing of its own runs.
            other.destroyForcibly().waitFor()
            val received = app().received()
            assertNull(claim("example:///library"))
            assertEquals("example:///library", received.next())
        } finally {
            other.destroyForcibly()
        }
    }

    @Test
    fun aFailedAcceptDoesNotEndTheListening() {
        val failures = ArrayDeque(listOf(SocketException("Too many open files"), SocketException("Too many open files")))
        val server = object : ServerSocket(0, 50, InetAddress.getLoopbackAddress()) {
            override fun accept(): Socket = failures.removeFirstOrNull()?.let { throw it } ?: super.accept()
        }
        val taken = LinkedBlockingQueue<String>()
        val listening = thread(isDaemon = true) {
            server.acceptUntilClosed({ _, _, _, _ -> }, pause = 1.milliseconds) { taken += it.getInputStream().bufferedReader().readLine() }
        }
        server.use {
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { it.getOutputStream().write("a start\n".toByteArray()) }
            assertEquals("a start", taken.next())
        }
        listening.join(5_000)
        assertFalse(listening.isAlive, "closing the socket ends it")
    }
}

/** The other process of [SingleInstanceTest]: the app of the directory `args[0]`, printing the links it takes. */
object SingleInstanceHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val instance = checkNotNull(SingleInstance.claim(Path.of(args[0]), link = null, appName = "Example", linkScheme = "example:"))
        println("claimed")
        instance.receive { println("link $it") }
        Thread.sleep(Long.MAX_VALUE)
    }
}
