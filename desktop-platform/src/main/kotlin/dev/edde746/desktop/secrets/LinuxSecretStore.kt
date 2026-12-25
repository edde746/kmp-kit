package dev.edde746.desktop.secrets

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.w
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.Properties

/**
 * [SecretStore] on Linux: the Secret Service ([service], libsecret) where the session has one, else the file
 * [fallbackFile], readable by this user alone. Many Linux desktops have no Secret Service (no keyring daemon, a minimal
 * window manager, a sandbox without the portal); without the file the app's sign-ins couldn't last there.
 *
 * The file is no secret store: any program running as this user can read it. While it holds secrets,
 * [unprotectedFile] names it, for the app to tell the user. It is used when [service] fails with a
 * [SecretServiceUnavailableException]; any other failure (a locked keyring, one that doesn't answer) fails the call, so
 * a secret the service holds isn't taken for a missing one.
 *
 * The file holds the changes the service hasn't taken: values written, keys deleted and prefixes cleared without it.
 * They are newer than what the service holds, so every call first hands them over and only then asks the service. A key
 * written or deleted there stays in the file's care until the service takes it, whatever the service fails with.
 *
 * Use one store per [fallbackFile], in a directory no other process uses (one the app owns through
 * [SingleInstance][dev.edde746.desktop.SingleInstance]): nothing else guards the file. The store's calls run one at a
 * time, and wait as long as the user leaves a keyring's prompt open.
 */
public class LinuxSecretStore(
    private val service: SecretStore,
    fallbackFile: Path,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : SecretStore {
    private val file = SecretFile(fallbackFile)

    /** Held for a whole call, so no change is handed over on top of a newer one. */
    private val turn = Mutex()

    /** Whether the last call was answered from the file. Under [turn]. */
    private var fileInUse = false

    override val unprotectedFile: Path? get() = if (file.holdsValues) file.path else null

    override suspend fun get(key: String): ByteArray? = call(key, { service.get(key) }) { get(key) }

    /**
     * [get] for a caller that drops something when the secret is gone: null only when there is none for certain. Where
     * the service can't be asked and the file knows nothing of [key], the service may hold it and answer again later (a
     * keyring app that isn't running, a session without one): throws [SecretServiceUnavailableException].
     */
    public suspend fun getCertain(key: String): ByteArray? = call(key, { service.get(key) }) {
        if (!knows(key)) throw SecretServiceUnavailableException("There is no Secret Service to ask for the secret")
        get(key)
    }

    override suspend fun put(key: String, value: ByteArray): Unit = call(key, { service.put(key, value) }) { put(key, value) }

    override suspend fun delete(key: String): Unit = call(key, { service.delete(key) }) { delete(key) }

    override suspend fun deleteAll(prefix: String): Unit = call(null, { service.deleteAll(prefix) }) { deleteAll(prefix) }

    /** [key]: the one the call is about, null for several. */
    private suspend fun <T> call(key: String?, inService: suspend () -> T, inFile: SecretFile.() -> T): T = turn.withLock {
        withContext(Dispatchers.IO) {
            try {
                handOver()
                inService().also { fileInUse = false }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                if (e !is SecretServiceUnavailableException && (key == null || !file.holds(key))) throw e
                if (!fileInUse) log.w(TAG, e) { "The Secret Service can't be used: secrets are kept unencrypted in ${file.path}, readable by this user alone" }
                fileInUse = true
                file.inFile()
            }
        }
    }

    /** Hands the service the file's changes, cleared prefixes first (a value in the file was written after them). */
    private suspend fun handOver() {
        val pending = file.pending()
        if (pending.isEmpty()) return
        for (prefix in pending.clearedPrefixes) service.deleteAll(prefix)
        for ((key, value) in pending.values) if (value == null) service.delete(key) else service.put(key, value)
        file.clear()
    }

    private companion object {
        const val TAG = "LinuxSecretStore"
    }
}

/**
 * No Secret Service to keep secrets in: libsecret is missing, nothing provides the service on the D-Bus session bus, or
 * it has no default collection.
 */
public class SecretServiceUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * The changes of [LinuxSecretStore] the Secret Service hasn't taken, in the file at [path]: a Properties file, one
 * Base64 value per key written, [DELETED] for a key deleted, and a [CLEARED]-prefixed name per prefix cleared. Readable
 * and writable by this user alone (0600) and replaced as a whole on every change (written beside it, synced, then moved
 * over it), so a crash leaves the old or the new file; deleted once empty. Its functions block, and take one caller at
 * a time.
 */
internal class SecretFile(val path: Path) {
    /** What the file holds: the cleared prefixes, and per key its value or null for deleted. */
    class Pending(val clearedPrefixes: List<String>, val values: Map<String, ByteArray?>) {
        fun isEmpty() = clearedPrefixes.isEmpty() && values.isEmpty()
    }

    /** Whether the file held a value, not only deletions, when it was last read or written. */
    @Volatile var holdsValues = false
        private set

    /** Whether [key] was written or deleted here. */
    fun holds(key: String): Boolean = read().getProperty(key) != null

    /** Whether [key] was written, deleted or cleared here, so [get] answers for the service too. */
    fun knows(key: String): Boolean = read().stringPropertyNames().any { it == key || it.startsWith(CLEARED) && key.startsWith(it.removePrefix(CLEARED)) }

    /** The value [key] was given here, or null: deleted here, under a prefix cleared here, or never written here. */
    fun get(key: String): ByteArray? = read().getProperty(key)?.let(::decode)

    fun put(key: String, value: ByteArray) = change { it.setProperty(key, Base64.getEncoder().encodeToString(value)) }

    fun delete(key: String) = change { it.setProperty(key, DELETED) }

    fun deleteAll(prefix: String) = change { entries ->
        entries.keys.removeIf { (it as String).startsWith(prefix) && !it.startsWith(CLEARED) }
        entries.setProperty(CLEARED + prefix, "")
    }

    fun pending(): Pending {
        val entries = read()
        val (cleared, keys) = entries.stringPropertyNames().partition { it.startsWith(CLEARED) }
        return Pending(cleared.map { it.removePrefix(CLEARED) }, keys.associateWith { decode(entries.getProperty(it)) })
    }

    /** Drops every change: the service has taken them. */
    fun clear() = change { it.clear() }

    private fun decode(value: String): ByteArray? = if (value == DELETED) null else Base64.getDecoder().decode(value)

    private fun change(block: (Properties) -> Unit) {
        val entries = read()
        val before = entries.clone()
        block(entries)
        if (entries != before) write(entries)
    }

    private fun read(): Properties {
        val entries = Properties()
        try {
            Files.newBufferedReader(path).use(entries::load)
        } catch (_: NoSuchFileException) {
            // Nothing was kept in the file yet.
        }
        noteValues(entries)
        return entries
    }

    private fun write(entries: Properties) {
        if (entries.isEmpty) {
            Files.deleteIfExists(path)
        } else {
            path.parent?.let { Files.createDirectories(it) }
            val temporary = Files.createTempFile(path.parent ?: Path.of("."), ".${path.fileName}.", ".tmp", OWNER_ONLY)
            try {
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                    entries.store(Channels.newOutputStream(channel), null)
                    // On disk before the move, or a crash could publish a file whose contents were never written.
                    channel.force(true)
                }
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        noteValues(entries)
    }

    private fun noteValues(entries: Properties) {
        holdsValues = entries.any { (name, value) -> value != DELETED && !(name as String).startsWith(CLEARED) }
    }

    internal companion object {
        /** A key deleted without the service: no Base64 value has a `-`. */
        const val DELETED = "-"

        /** Names a prefix cleared without the service; no app's key starts with a NUL. */
        const val CLEARED = "\u0000cleared:"

        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
    }
}
