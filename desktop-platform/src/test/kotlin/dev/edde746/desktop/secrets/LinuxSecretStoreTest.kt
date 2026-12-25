package dev.edde746.desktop.secrets

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxSecretStoreTest {
    private val folder: Path = Files.createTempDirectory("secrets")
    private val path: Path = folder.resolve("secrets.properties")
    private val token = "session-token".encodeToByteArray()
    private val newer = "newer-token".encodeToByteArray()

    /** A Secret Service in memory, whose calls fail with [failure] while it is set. */
    private class Service(var failure: Exception?) : SecretStore {
        constructor(available: Boolean) : this(if (available) null else SecretServiceUnavailableException("no Secret Service"))

        var available: Boolean
            get() = failure == null
            set(value) { failure = if (value) null else SecretServiceUnavailableException("no Secret Service") }

        val entries = HashMap<String, ByteArray>()

        override suspend fun get(key: String): ByteArray? = answer { entries[key] }

        override suspend fun put(key: String, value: ByteArray) = answer { entries[key] = value }

        override suspend fun delete(key: String) = answer { entries.remove(key); Unit }

        override suspend fun deleteAll(prefix: String) = answer { entries.keys.removeIf { it.startsWith(prefix) }; Unit }

        private fun <T> answer(block: () -> T): T {
            failure?.let { throw it }
            return block()
        }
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
    fun aCertainReadFailsForASecretOnlyTheMissingServiceKnowsOf() = runBlocking<Unit> {
        val service = Service(available = true)
        val store = store(service)
        store.put("account.session", token)
        store.put("profile.1.server", token)
        store.put("profile.2.server", token)
        assertContentEquals(token, store.getCertain("account.session"))
        assertNull(store.getCertain("account.other"), "the service has none")

        service.available = false
        assertNull(store.get("account.session"), "a plain read has no answer")
        assertFailsWith<SecretServiceUnavailableException> { store.getCertain("account.session") }
        store.delete("account.session")
        store.deleteAll("profile.1.")
        store.put("account.new", newer)
        assertNull(store.getCertain("account.session"), "deleted here")
        assertNull(store.getCertain("profile.1.server"), "cleared here")
        assertContentEquals(newer, store.getCertain("account.new"))
        assertFailsWith<SecretServiceUnavailableException> { store.getCertain("profile.2.server") }
    }

    /** The answer says itself whether it is certain: the service coming back for the next call changes nothing in it. */
    @Test
    fun aCertainReadStillFailsWhenTheServiceIsBackForACallThatWaitedForIt() = runBlocking {
        val keyring = Service(available = false)
        val asked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val pausing = object : SecretStore by keyring {
            override suspend fun getCertain(key: String): ByteArray? {
                if (asked.complete(Unit)) {
                    resume.await()
                    throw SecretServiceUnavailableException("no Secret Service")
                }
                return keyring.get(key)
            }
        }
        keyring.entries["account.session"] = token
        val store = LinuxSecretStore(pausing, path, log = { _, _, _, _ -> })
        val first = async { runCatching { store.getCertain("account.session") } }
        asked.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { store.getCertain("account.session") }
        keyring.available = true
        resume.complete(Unit)
        assertContentEquals(token, second.await())
        assertTrue(first.await().exceptionOrNull() is SecretServiceUnavailableException)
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

    /** The keyring holds the secret and fails for a moment, as libsecret reports it: nothing may take it for missing. */
    @Test
    fun aServiceThatFailsFailsTheCallAndLeavesItsSecretsAlone() = runBlocking {
        val failures = listOf(
            GLibError("g-dbus-error-quark", 4, "NO_REPLY"),
            GLibError("g-dbus-error-quark", 12, "TIMEOUT"),
            GLibError("g-dbus-error-quark", 15, "DISCONNECTED"),
            GLibError("g-dbus-error-quark", 20, "TIMED_OUT"),
            GLibError("g-io-error-quark", 18, "CLOSED"),
            GLibError("g-io-error-quark", 24, "TIMED_OUT"),
            GLibError("g-io-error-quark", 44, "BROKEN_PIPE"),
            GLibError("secret-error", 2, "IS_LOCKED"),
        )
        for (error in failures) {
            val service = Service(available = true)
            val store = store(service)
            store.put("account.session", token)
            service.failure = libsecretFailure("lookup", error)
            assertFailsWith<IllegalStateException>(error.message) { store.get("account.session") }
            assertFailsWith<IllegalStateException>(error.message) { store.put("account.session", newer) }
            assertFailsWith<IllegalStateException>(error.message) { store.delete("account.session") }
            assertFailsWith<IllegalStateException>(error.message) { store.deleteAll("account.") }
            assertFalse(Files.exists(path), "${error.message}: nothing in plain text")
            assertNull(store.unprotectedFile, error.message)
            service.failure = null
            assertContentEquals(token, store.get("account.session"), error.message)
        }
    }

    @Test
    fun theFileKeepsItsChangesUntilTheServiceHasTakenThemAll() = runBlocking {
        val service = Service(available = false)
        val store = store(service)
        store.put("account.session", token)
        service.failure = libsecretFailure("store", GLibError("g-dbus-error-quark", 4, "NO_REPLY"))
        assertFailsWith<IllegalStateException> { store.get("profile.1.server") }
        assertEquals(path, store.unprotectedFile, "the secret still lies in the file")
        service.failure = null
        assertContentEquals(token, store.get("account.session"))
        assertNull(store.unprotectedFile)
    }

    /** A sign-in kept in the file while the keyring stays locked: it lasts, and can be renewed or ended there. */
    @Test
    fun aKeyInTheFileStaysUsableWhileTheServiceRefuses() = runBlocking {
        val service = Service(available = false)
        service.entries += mapOf("account.session" to token, "profile.1.server" to token)
        store(service).put("account.session", newer)
        service.failure = libsecretFailure("store", GLibError("g-io-error-quark", 0, "user interaction failed"), sandboxFile = true)
        val store = store(service)
        assertContentEquals(newer, store.get("account.session"))
        store.delete("account.session")
        assertNull(store.get("account.session"), "the keyring's old copy doesn't count")
        store.put("account.session", newer)
        assertFailsWith<IllegalStateException>("a secret only the keyring holds") { store.get("profile.1.server") }
        assertFailsWith<IllegalStateException>("no other secret goes into the file") { store.put("profile.1.server", newer) }

        service.failure = null
        assertContentEquals(newer, store.get("account.session"))
        assertContentEquals(newer, service.entries["account.session"])
        assertContentEquals(token, store.get("profile.1.server"))
        assertFalse(Files.exists(path))
    }

    @Test
    fun theStoreNamesItsFileOnlyWhileItHoldsSecrets() = runBlocking {
        val store = store(Service(available = false))
        assertNull(store.get("account.session"))
        assertNull(store.unprotectedFile, "nothing was stored")
        store.put("account.session", token)
        assertEquals(path, store.unprotectedFile)
        store.delete("account.session")
        assertNull(store.unprotectedFile, "the file only remembers a deletion")
        store.deleteAll("account.")
        assertNull(store.unprotectedFile)
    }

    @Test
    fun aFileOfAnEarlierVersionIsReadAndHandedOver() = runBlocking {
        Files.writeString(
            path,
            """
            #Tue Jun 02 10:00:00 CEST 2026
            \u0000cleared\:profile.1.=
            account.old=-
            account.session=c2Vzc2lvbi10b2tlbg\=\=
            """.trimIndent(),
        )
        Files.createFile(folder.resolve("secrets.properties.lock"))
        val service = Service(available = false)
        service.entries += mapOf("profile.1.server" to newer, "profile.2.server" to newer, "account.old" to newer)
        val store = store(service)
        assertContentEquals(token, store.get("account.session"))
        assertNull(store.get("account.old"))

        service.available = true
        assertContentEquals(token, store.get("account.session"))
        assertEquals(setOf("account.session", "profile.2.server"), service.entries.keys)
        assertFalse(Files.exists(path))
    }

    @Test
    fun aWriteWaitsForAHandoverUnderWayAndIsNotClearedByIt() = runBlocking {
        val keyring = Service(available = false)
        val handingOver = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val pausing = object : SecretStore by keyring {
            override suspend fun put(key: String, value: ByteArray) {
                calls += "put $key"
                keyring.put(key, value)
            }

            override suspend fun deleteAll(prefix: String) {
                calls += "deleteAll $prefix"
                if (keyring.available) {
                    handingOver.complete(Unit)
                    resume.await()
                }
                keyring.deleteAll(prefix)
            }
        }
        val store = LinuxSecretStore(pausing, path, log = { _, _, _, _ -> })
        store.deleteAll("profile.1.")
        keyring.entries["profile.1.server"] = token
        keyring.available = true
        calls.clear()

        val read = async { store.get("profile.1.server") }
        handingOver.await()
        val write = async(start = CoroutineStart.UNDISPATCHED) { store.put("profile.1.server", newer) }
        resume.complete(Unit)
        assertNull(read.await(), "cleared")
        write.await()
        assertEquals(listOf("deleteAll profile.1.", "put profile.1.server"), calls)
        assertContentEquals(newer, store.get("profile.1.server"))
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
}
