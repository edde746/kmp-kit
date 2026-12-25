package dev.edde746.desktop.secrets

import kotlinx.coroutines.runBlocking
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.Variant
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** libsecret against the session's Secret Service: Linux with a Secret Service on the session bus (CI's keyring). */
class LibsecretStoreTest {
    private val prefix = "test.${System.nanoTime()}."
    private val store = LibsecretStore("org.example.DesktopPlatformTest") { key -> "desktop-platform test: $key" }
    private val token = "session-token".encodeToByteArray()
    private val onCi = System.getenv("CI") == "true"

    @BeforeTest
    fun linuxWithASecretService() = runBlocking<Unit> {
        assumeTrue("libsecret", System.getProperty("os.name").startsWith("Linux"))
        try {
            store.get("${prefix}probe")
        } catch (e: SecretServiceUnavailableException) {
            // CI has one: without it nothing here would run, and nobody would hear of it.
            if (onCi) throw e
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

    /**
     * A keyring the user keeps locked: gnome-keyring's prompt, which has no display on CI, ends as a dismissed one. Only
     * on CI, whose keyring's password the test knows: elsewhere it would lock the user's own.
     */
    @Test
    fun aLockedKeyringFailsTheCallInsteadOfHidingWhatItHolds() = runBlocking {
        assumeTrue("CI's keyring", onCi)
        store.put("${prefix}session", token)
        keyring { service -> service.Lock(listOf(login)) }
        assertHeldBehindTheLock()
    }

    /**
     * A login without a password starts the keyring locked, and gnome-keyring then finds its items under another schema
     * name. This process keeps the session it had with the keyring before, which the new one doesn't know.
     */
    @Test
    fun aKeyringStartedAgainAndLockedFailsTheCallInsteadOfHidingWhatItHolds() = runBlocking {
        assumeTrue("CI's keyring", onCi)
        store.put("${prefix}session", token)
        startKeyringAgain()
        assertHeldBehindTheLock()
    }

    @Test
    fun aKeyringStartedAgainIsAskedOverANewSession() = runBlocking {
        assumeTrue("CI's keyring", onCi)
        store.put("${prefix}session", token)
        startKeyringAgain()
        unlock()
        assertContentEquals(token, store.getCertain("${prefix}session"))
        startKeyringAgain()
        unlock()
        store.put("${prefix}session", ByteArray(3))
        assertContentEquals(ByteArray(3), store.get("${prefix}session"))
        store.deleteAll(prefix)
    }

    /** The locked keyring holds the session's secret; ends with it unlocked and empty again. */
    private suspend fun assertHeldBehindTheLock() {
        try {
            assertFailsWith<IllegalStateException> { store.get("${prefix}session") }
            assertFailsWith<IllegalStateException> { store.getCertain("${prefix}session") }
            assertFailsWith<IllegalStateException> { store.delete("${prefix}session") }
            assertFailsWith<IllegalStateException> { store.deleteAll(prefix) }
            assertNull(store.get("${prefix}other"), "a key it doesn't hold is still missing")
            assertFailsWith<IllegalStateException>("not every keyring tells what it holds locked") { store.delete("${prefix}other") }
            assertFailsWith<IllegalStateException>("not every keyring tells what it holds locked") { store.getCertain("${prefix}other") }
        } finally {
            unlock()
        }
        assertContentEquals(token, store.get("${prefix}session"), "it is still there")
        assertNull(store.getCertain("${prefix}other"))
        store.deleteAll(prefix)
        assertNull(store.get("${prefix}session"))
    }

    private val login = DBusPath("/org/freedesktop/secrets/collection/login")

    private fun <T> keyring(use: (SecretService) -> T): T = DBusConnectionBuilder.forSessionBus().withShared(false).build().use { bus ->
        use(bus.getRemoteObject("org.freedesktop.secrets", "/org/freedesktop/secrets", SecretService::class.java))
    }

    private fun startKeyringAgain() {
        val start = ProcessBuilder("gnome-keyring-daemon", "--replace", "--components=secrets").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        assertEquals(0, start.waitFor(), "gnome-keyring-daemon --replace")
    }

    private fun unlock() = DBusConnectionBuilder.forSessionBus().withShared(false).build().use { bus ->
        val session = bus.getRemoteObject("org.freedesktop.secrets", "/org/freedesktop/secrets", SecretService::class.java).OpenSession("plain", Variant("")).session
        bus.getRemoteObject("org.freedesktop.secrets", "/org/freedesktop/secrets", GnomeKeyring::class.java)
            .UnlockWithMasterPassword(login, Secret(session, ByteArray(0), "ci".toByteArray(), "text/plain"))
    }
}

/** What the test needs of the Secret Service beyond libsecret's password functions. */
@Suppress("FunctionName")
@DBusInterfaceName("org.freedesktop.Secret.Service")
internal interface SecretService : DBusInterface {
    fun Lock(objects: List<DBusPath>): Locked
    fun OpenSession(algorithm: String, input: Variant<*>): Opened
}

internal class Locked(@field:Position(0) val paths: List<DBusPath>, @field:Position(1) val prompt: DBusPath) : Tuple()

internal class Opened(@field:Position(0) val output: Variant<*>, @field:Position(1) val session: DBusPath) : Tuple()

/** The Secret Service's `(oayays)`. */
internal class Secret(
    @field:Position(0) val session: DBusPath,
    @field:Position(1) val parameters: ByteArray,
    @field:Position(2) val value: ByteArray,
    @field:Position(3) val contentType: String,
) : Struct()

/** gnome-keyring's own way to unlock a collection without a prompt. */
@Suppress("FunctionName")
@DBusInterfaceName("org.gnome.keyring.InternalUnsupportedGuiltRiddenInterface")
internal interface GnomeKeyring : DBusInterface {
    fun UnlockWithMasterPassword(collection: DBusPath, master: Secret)
}
