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
import kotlin.test.assertFailsWith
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

    /**
     * A keyring the user keeps locked: gnome-keyring's prompt, which has no display on CI, ends as a dismissed one. Only
     * on CI, whose keyring's password the test knows: elsewhere it would lock the user's own.
     */
    @Test
    fun aLockedKeyringFailsTheCallInsteadOfHidingWhatItHolds() = runBlocking {
        assumeTrue("CI's keyring", System.getenv("CI") == "true")
        store.put("${prefix}session", token)
        DBusConnectionBuilder.forSessionBus().withShared(false).build().use { bus ->
            val service = bus.getRemoteObject("org.freedesktop.secrets", "/org/freedesktop/secrets", SecretService::class.java)
            val login = DBusPath("/org/freedesktop/secrets/collection/login")
            service.Lock(listOf(login))
            try {
                assertFailsWith<IllegalStateException> { store.get("${prefix}session") }
                assertFailsWith<IllegalStateException> { store.delete("${prefix}session") }
                assertFailsWith<IllegalStateException> { store.deleteAll(prefix) }
                assertNull(store.get("${prefix}other"), "a key it doesn't hold is still missing")
            } finally {
                val session = service.OpenSession("plain", Variant("")).session
                bus.getRemoteObject("org.freedesktop.secrets", "/org/freedesktop/secrets", GnomeKeyring::class.java)
                    .UnlockWithMasterPassword(login, Secret(session, ByteArray(0), "ci".toByteArray(), "text/plain"))
            }
        }
        assertContentEquals(token, store.get("${prefix}session"), "it is still there")
        store.deleteAll(prefix)
        assertNull(store.get("${prefix}session"))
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
