package com.edde746.desktop.secrets

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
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
import kotlin.test.assertFalse
import kotlin.test.assertNull

class LinuxSecretStoreTest {
    private val folder: Path = Files.createTempDirectory("secrets")
    private val path: Path = folder.resolve("secrets.properties")
    private val token = "session-token".encodeToByteArray()

    /** A Secret Service in memory, or none on the bus ([available] false). */
    private class Service(var available: Boolean) : SecretStore {
        val entries = HashMap<String, ByteArray>()

        override suspend fun get(key: String): ByteArray? = answer { entries[key] }

        override suspend fun put(key: String, value: ByteArray) = answer { entries[key] = value }

        override suspend fun delete(key: String) = answer { entries.remove(key); Unit }

        private fun <T> answer(block: () -> T): T = if (available) block() else throw SecretServiceUnavailableException("no Secret Service")
    }

    private fun store(service: Service) = LinuxSecretStore(service, SecretFile(path))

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
        assertContentEquals(token, store.get("account.session"), "still found while only the file has it")
        store.put("account.session", token)
        assertContentEquals(token, service.entries["account.session"])
        assertNull(SecretFile(path).get("account.session"), "the file's copy is gone")
        store.delete("account.session")
        assertNull(store.get("account.session"))
    }
}
