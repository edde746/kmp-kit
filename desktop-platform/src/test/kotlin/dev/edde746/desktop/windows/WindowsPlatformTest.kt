package dev.edde746.desktop.windows

import dev.edde746.desktop.secrets.WindowsCredentialStore
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The Win32 and Credential Manager paths themselves: Windows only. */
class WindowsPlatformTest {
    @BeforeTest
    fun windowsOnly() = assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))

    @Test
    fun twoDisplayChangeListenersCoexistAndClose() {
        val first = WindowsDisplayChanges(onResume = {}, onChange = {}, log = { _, _, _, _ -> })
        val second = WindowsDisplayChanges(onResume = {}, onChange = {}, log = { _, _, _, _ -> })
        first.close()
        first.close()
        second.close()
    }

    @Test
    fun theUsersFoldersAreKnown() {
        assertNotNull(WindowsKnownFolders.documents())
        assertNotNull(WindowsKnownFolders.videos())
    }

    @Test
    fun credentialsAreStoredInPartsAndDeletedByPrefix() = runBlocking {
        val prefix = "test.${System.nanoTime()}."
        val store = WindowsCredentialStore("org.example.desktop-platform-test/")
        val large = ByteArray(10_000) { it.toByte() }
        try {
            store.put("${prefix}large", large)
        } catch (e: IllegalStateException) {
            // A session without an interactive logon's credentials (a service, an SSH session) has no Credential Manager.
            if (e.message?.contains("error 1312") == true) assumeNoException("an interactive logon", e)
            throw e
        }
        store.put("${prefix}other.small", byteArrayOf(1, 2, 3))
        assertContentEquals(large, store.get("${prefix}large"))
        store.deleteAll("${prefix}large")
        assertNull(store.get("${prefix}large"))
        assertContentEquals(byteArrayOf(1, 2, 3), store.get("${prefix}other.small"))
        store.deleteAll(prefix)
        assertNull(store.get("${prefix}other.small"))
    }
}
