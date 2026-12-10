package com.edde746.desktop.secrets

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** libsecret against the session's Secret Service: Linux with a Secret Service on the session bus (CI's keyring). */
class LibsecretStoreTest {
    private val prefix = "test.${System.nanoTime()}."
    private val store = LibsecretStore("org.example.DesktopPlatformTest") { key -> "desktop-platform test: $key" }
    private val token = "session-token".encodeToByteArray()

    @BeforeTest
    fun linuxWithASecretService() = runBlocking<Unit> {
        assumeTrue("libsecret", System.getProperty("os.name").startsWith("Linux"))
        try {
            store.get("${prefix}probe")
        } catch (e: SecretServiceUnavailableException) {
            assumeNoException("a Secret Service on the session bus", e)
        }
    }

    @Test
    fun aSecretIsStoredReadAndDeleted() = runBlocking {
        store.put("${prefix}session", token)
        assertContentEquals(token, store.get("${prefix}session"))
        store.put("${prefix}empty", ByteArray(0))
        assertContentEquals(ByteArray(0), store.get("${prefix}empty"))
        store.delete("${prefix}session")
        store.delete("${prefix}session")
        assertNull(store.get("${prefix}session"))
        store.deleteAll(prefix)
    }

    @Test
    fun deleteAllRemovesEveryKeyUnderThePrefixAndNoOther() = runBlocking {
        store.put("${prefix}a.server", token)
        store.put("${prefix}a.tracker", token)
        store.put("${prefix}b.server", token)
        store.deleteAll("${prefix}a.")
        assertNull(store.get("${prefix}a.server"))
        assertNull(store.get("${prefix}a.tracker"))
        assertContentEquals(token, store.get("${prefix}b.server"))
        store.deleteAll(prefix)
        assertNull(store.get("${prefix}b.server"))
    }
}
