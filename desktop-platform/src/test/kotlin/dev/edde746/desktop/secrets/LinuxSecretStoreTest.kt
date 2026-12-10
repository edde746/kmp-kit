package dev.edde746.desktop.secrets

import com.sun.management.UnixOperatingSystemMXBean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxSecretStoreTest {
    private val folder: Path = Files.createTempDirectory("secrets")
    private val path: Path = folder.resolve("secrets.properties")
    private val token = "session-token".encodeToByteArray()
    private val newer = "newer-token".encodeToByteArray()

    /** A Secret Service in memory, or none on the bus ([available] false). */
    private class Service(var available: Boolean) : SecretStore {
        val entries = HashMap<String, ByteArray>()

        override suspend fun get(key: String): ByteArray? = answer { entries[key] }

        override suspend fun put(key: String, value: ByteArray) = answer { entries[key] = value }

        override suspend fun delete(key: String) = answer { entries.remove(key); Unit }

        override suspend fun deleteAll(prefix: String) = answer { entries.keys.removeIf { it.startsWith(prefix) }; Unit }

        private fun <T> answer(block: () -> T): T = if (available) block() else throw SecretServiceUnavailableException("no Secret Service")
    }

    private fun store(service: Service) = LinuxSecretStore(service, path, log = { _, _, _, _ -> })

    @BeforeTest
    fun posixOnly() = assumeTrue("POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun delete() = folder.deleteRecursively()

    @Test
    fun withoutASecretServiceSecretsGoToAFileOnlyThisUserCanReadAndTheStoreNamesIt() = runBlocking {
        val store = store(Service(available = false))
        assertNull(store.unprotectedFile, "nothing is named before the service turns out to be missing")
        store.put("account.session", token)
        assertContentEquals(token, store.get("account.session"))
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(path))
        assertEquals(path, store.unprotectedFile)
    }

    @Test
    fun withASecretServiceNothingIsWrittenToTheFile() = runBlocking {
        val store = store(Service(available = true))
        store.put("account.session", token)
        assertContentEquals(token, store.get("account.session"))
        assertFalse(Files.exists(path))
        assertNull(store.unprotectedFile)
    }

    @Test
    fun aSecretKeptInTheFileMovesIntoTheServiceOnceOneAppears() = runBlocking {
        val service = Service(available = false)
        store(service).put("account.session", token)

        service.available = true
        val store = store(service)
        assertContentEquals(token, store.get("account.session"))
        assertContentEquals(token, service.entries["account.session"], "the service has it")
        assertFalse(Files.exists(path), "the file is gone")
        assertNull(store.unprotectedFile)
        store.delete("account.session")
        assertNull(store.get("account.session"))
    }

    @Test
    fun aCredentialDeletedWhileTheServiceIsDownStaysDeletedOnceItIsBack() = runBlocking {
        val service = Service(available = true)
        val store = store(service)
        store.put("account.session", token)
        service.available = false
        store.delete("account.session")
        assertNull(store.get("account.session"))
        service.available = true
        assertNull(store.get("account.session"), "the keyring's old copy doesn't come back")
        assertNull(service.entries["account.session"])
    }

    @Test
    fun aCredentialReplacedWhileTheServiceIsDownKeepsItsNewValueOnceItIsBack() = runBlocking {
        val service = Service(available = true)
        val store = store(service)
        store.put("account.session", token)
        service.available = false
        store.put("account.session", newer)
        service.available = true
        assertContentEquals(newer, store.get("account.session"), "the keyring's stale copy doesn't shadow it")
        assertContentEquals(newer, service.entries["account.session"])
    }

    @Test
    fun aPrefixClearedWhileTheServiceIsDownIsClearedOnceItIsBackAndLaterWritesSurvive() = runBlocking {
        val service = Service(available = true)
        val store = store(service)
        store.put("profile.1.server", token)
        store.put("profile.1.tracker", token)
        store.put("profile.2.server", token)
        service.available = false
        store.deleteAll("profile.1.")
        store.put("profile.1.server", newer)
        assertNull(store.get("profile.1.tracker"))
        service.available = true
        assertNull(store.get("profile.1.tracker"))
        assertContentEquals(newer, store.get("profile.1.server"), "written after the clearing")
        assertContentEquals(token, store.get("profile.2.server"), "another prefix is untouched")
        assertEquals(setOf("profile.1.server", "profile.2.server"), service.entries.keys)
    }

    @Test
    fun aFailingSecretServiceIsNotMistakenForAMissingOne() = runBlocking {
        val locked = object : SecretStore {
            override suspend fun get(key: String): ByteArray? = error("libsecret lookup failed: locked")
            override suspend fun put(key: String, value: ByteArray) = error("libsecret store failed: locked")
            override suspend fun delete(key: String) = error("libsecret clear failed: locked")
            override suspend fun deleteAll(prefix: String) = error("libsecret search failed: locked")
        }
        val store = LinuxSecretStore(locked, path, log = { _, _, _, _ -> })
        assertFailsWith<IllegalStateException> { store.put("session", token) }
        assertFailsWith<IllegalStateException> { store.get("session") }
        assertFalse(Files.exists(path), "nothing in the file")
        assertNull(store.unprotectedFile)
    }

    @Test
    fun aFileThatCannotBeWrittenFailsTheWrite() = runBlocking {
        val store = store(Service(available = false))
        Files.setPosixFilePermissions(folder, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE))
        try {
            assertFailsWith<IOException> { store.put("session", token) }
        } finally {
            Files.setPosixFilePermissions(folder, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))
        }
        assertNull(store.get("session"))
    }

    @Test
    fun twoFilesOfOnePathLoseNoChange() = runBlocking {
        val first = SecretFile(path)
        val second = SecretFile(path)
        (0 until 40).map { i -> async(Dispatchers.IO) { (if (i % 2 == 0) first else second).turn { put("key$i", token) } } }.awaitAll()
        assertEquals((0 until 40).map { "key$it" }.toSet(), SecretFile(path).turn { pending().values.keys })
    }

    /** The path's in-process lock, which runs [afterLock] on the locking thread once it has the lock. */
    private class HookedMutex(private val mutex: Mutex = Mutex()) : Mutex by mutex {
        @Volatile var afterLock: () -> Unit = {}

        override suspend fun lock(owner: Any?) {
            mutex.lock(owner)
            afterLock()
        }
    }

    private fun hookedLock() = HookedMutex().also { SecretFile.pathLocks[path.toAbsolutePath().normalize()] = it }

    /** A wait for the lock that times out just as it gets it still lets it go: the path's next turn isn't stranded. */
    @Test
    fun aTurnWhoseWaitTimesOutAsItGetsTheLockLeavesItFree() = runBlocking {
        val lock = hookedLock()
        lock.lock()
        // The turn waits for the lock, gets it, then keeps its thread past the wait: the timeout comes after the lock is
        // got, before the wait returns.
        lock.afterLock = { Thread.sleep(300) }
        val turn = async(Dispatchers.Default) { runCatching { SecretFile(path, lockWaitMillis = 100).turn { } } }
        delay(30)
        lock.unlock()
        turn.await()
        lock.afterLock = {}
        withContext(Dispatchers.Default) { SecretFile(path, lockWaitMillis = 2_000).turn { } }
    }

    /** A turn cancelled as it opens the lock file closes it. */
    @Test
    fun aTurnCancelledAsItOpensTheLockFileLeavesItClosed() = runBlocking {
        val system = ManagementFactory.getOperatingSystemMXBean()
        assumeTrue("an open file count", system is UnixOperatingSystemMXBean)
        val open = { (system as UnixOperatingSystemMXBean).openFileDescriptorCount }
        val caller = Executors.newSingleThreadExecutor()
        val lock = hookedLock()
        try {
            SecretFile(path).turn { }
            val before = open()
            repeat(20) {
                val locked = CountDownLatch(1)
                // Once the lock is got, the caller's thread is kept busy: the file is opened on another one meanwhile,
                // and the turn is cancelled before it can come back.
                lock.afterLock = { caller.execute { Thread.sleep(100) }; locked.countDown() }
                val turn = launch(caller.asCoroutineDispatcher()) { SecretFile(path).turn { } }
                locked.await()
                Thread.sleep(30)
                turn.cancelAndJoin()
            }
            assertTrue(open() - before < 10, "${open() - before} files left open")
        } finally {
            caller.shutdown()
        }
    }

    @Test
    fun aStoreReplayingAClearedPrefixCannotDeleteAnotherStoresNewerWrite() = runBlocking {
        val keyring = Service(available = true)
        keyring.entries["profile.1.server"] = token
        val replaying = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        // The first store's keyring stops in the middle of its replay until the test lets it go on.
        val pausing = object : SecretStore by keyring {
            override suspend fun deleteAll(prefix: String) {
                replaying.complete(Unit)
                resume.await()
                keyring.deleteAll(prefix)
            }
        }
        val first = LinuxSecretStore(pausing, path, log = { _, _, _, _ -> })
        val second = store(keyring)
        keyring.available = false
        second.deleteAll("profile.1.")
        keyring.available = true

        val read = async(Dispatchers.Default) { first.get("profile.1.server") }
        replaying.await()
        val write = async(Dispatchers.Default) { second.put("profile.1.server", newer) }
        delay(200)
        assertFalse(write.isCompleted, "the second store waits for the first one's turn")
        resume.complete(Unit)
        assertNull(read.await(), "cleared")
        write.await()
        assertContentEquals(newer, keyring.entries["profile.1.server"], "the newer write survives the replay")
        assertContentEquals(newer, first.get("profile.1.server"))
    }

    @Test
    fun anotherProcessesTurnIsWaitedForAndItsChangeKept() = runBlocking {
        val holder = holdInAnotherProcess(millis = 1_000)
        try {
            val started = System.nanoTime()
            store(Service(available = false)).put("parent", token)
            assertTrue((System.nanoTime() - started) / 1_000_000 >= 500, "waited for the other process")
            assertEquals(0, holder.waitFor())
            assertEquals(setOf("parent", "child"), SecretFile(path).turn { pending().values.keys })
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test
    fun aTurnWaitsBoundedForAnotherProcessThenFailsLoudly() = runBlocking {
        val holder = holdInAnotherProcess(millis = 30_000)
        try {
            val failure = assertFailsWith<IOException> { SecretFile(path, lockWaitMillis = 300).turn { put("parent", token) } }
            assertTrue("another process" in failure.message.orEmpty(), failure.message)
        } finally {
            holder.destroyForcibly().waitFor()
        }
    }

    /** A JVM of its own holding a turn of [path] for [millis], then writing `child`: started once it holds it. */
    private fun holdInAnotherProcess(millis: Long): Process {
        val java = ProcessHandle.current().info().command().orElseThrow()
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), SecretFileHolder::class.java.name, path.toString(), millis.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        assertEquals("held", process.inputReader().readLine(), "the other process holds the file")
        return process
    }
}

/** The other process of [LinuxSecretStoreTest]: holds a turn of the file `args[0]` for `args[1]` ms. */
object SecretFileHolder {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        SecretFile(Path.of(args[0])).turn {
            println("held")
            System.out.flush()
            delay(args[1].toLong())
            put("child", "child-token".encodeToByteArray())
        }
    }
}
