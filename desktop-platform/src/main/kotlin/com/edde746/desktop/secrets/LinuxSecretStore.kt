package com.edde746.desktop.secrets

import com.edde746.desktop.DesktopLog
import com.edde746.desktop.w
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
import java.util.concurrent.ConcurrentHashMap

/**
 * [SecretStore] on Linux: the Secret Service ([service], libsecret) where the session has one, else the file
 * [fallbackFile], readable by this user alone. Many Linux desktops have no Secret Service (no keyring daemon, a minimal
 * window manager, a sandbox without the portal); without the file the app's sign-ins couldn't last there. The file is
 * the app's explicit choice: [LibsecretStore] alone keeps nothing outside the Secret Service.
 *
 * The file is no secret store: any program running as this user can read it. While it holds secrets,
 * [unprotectedFile] names it, for the app to tell the user.
 *
 * The file holds the changes the Secret Service hasn't taken yet: each value written, key deleted and prefix cleared
 * while the service was unavailable (absent, or down for a moment). They are newer than what the service holds, so
 * every call first hands them to the service once it answers again, in order, and only then asks it; until then the
 * file answers. A credential deleted during an outage so stays deleted, and one replaced stays replaced.
 */
public class LinuxSecretStore(
    private val service: SecretStore,
    fallbackFile: Path,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : SecretStore {
    private val file = SecretFile(fallbackFile)
    private val lock = Mutex()

    /** Whether the file holds secrets the service hasn't taken. */
    @Volatile private var fileInUse = false

    override val unprotectedFile: Path? get() = if (fileInUse) file.path else null

    override suspend fun get(key: String): ByteArray? = call({ service.get(key) }) { file.get(key) }

    override suspend fun put(key: String, value: ByteArray): Unit = call({ service.put(key, value) }) { file.put(key, value) }

    override suspend fun delete(key: String): Unit = call({ service.delete(key) }) { file.delete(key) }

    override suspend fun deleteAll(prefix: String): Unit = call({ service.deleteAll(prefix) }) { file.deleteAll(prefix) }

    /**
     * [inService] once the service has taken the file's changes; [inFile] while the service is unavailable. Other
     * failures of the service fail the call.
     */
    private suspend fun <T> call(inService: suspend () -> T, inFile: suspend () -> T): T = lock.withLock {
        try {
            reconcile()
            inService()
        } catch (e: SecretServiceUnavailableException) {
            if (!fileInUse) log.w(TAG, e) { "No Secret Service: secrets are kept unencrypted in ${file.path}, readable by this user alone" }
            fileInUse = true
            inFile()
        }
    }

    /** Hands the service the file's changes, cleared prefixes first (a value in the file was written after them). */
    private suspend fun reconcile() {
        val pending = file.pending()
        if (pending.isEmpty()) {
            fileInUse = false
            return
        }
        for (prefix in pending.clearedPrefixes) service.deleteAll(prefix)
        for ((key, value) in pending.values) if (value == null) service.delete(key) else service.put(key, value)
        file.forget(pending)
        fileInUse = false
    }

    private companion object {
        const val TAG = "LinuxSecretStore"
    }
}

/** No Secret Service to keep secrets in: libsecret is missing, or nothing answers for it on the D-Bus session bus. */
public class SecretServiceUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * The changes of [LinuxSecretStore] the Secret Service hasn't taken, in the file at [path]: a Properties file, one
 * Base64 value per key written, [DELETED] for a key deleted, and a [CLEARED]-prefixed name per prefix cleared. Readable
 * and writable by this user alone (0600) and replaced as a whole on every change (written beside it, synced, then moved
 * over it), so a crash leaves the old or the new file; deleted once empty. Each change locks the file (`<name>.lock`,
 * a lock other processes see too) and, within this process, its path, so every [SecretFile] of one path takes its turn.
 * A file that can't be read or written fails the call.
 */
internal class SecretFile(val path: Path) {
    /** What the file holds: the cleared prefixes, and per key its value or null for deleted. */
    class Pending(val clearedPrefixes: Set<String>, val values: Map<String, ByteArray?>) {
        fun isEmpty() = clearedPrefixes.isEmpty() && values.isEmpty()
    }

    /** The value [key] was given here, or null: deleted here, under a prefix cleared here, or never written here. */
    suspend fun get(key: String): ByteArray? = locked { entries -> entries.getProperty(key)?.takeIf { it != DELETED }?.let(Base64.getDecoder()::decode) }

    suspend fun put(key: String, value: ByteArray) = change { it.setProperty(key, Base64.getEncoder().encodeToString(value)) }

    suspend fun delete(key: String) = change { it.setProperty(key, DELETED) }

    suspend fun deleteAll(prefix: String) = change { entries ->
        entries.keys.removeIf { (it as String).startsWith(prefix) && !it.startsWith(CLEARED) }
        entries.setProperty(CLEARED + prefix, "")
    }

    suspend fun pending(): Pending = locked { entries ->
        val names = entries.stringPropertyNames()
        Pending(
            clearedPrefixes = names.filter { it.startsWith(CLEARED) }.mapTo(mutableSetOf()) { it.removePrefix(CLEARED) },
            values = names.filterNot { it.startsWith(CLEARED) }.associateWith { name ->
                entries.getProperty(name).takeIf { it != DELETED }?.let(Base64.getDecoder()::decode)
            },
        )
    }

    /** Drops what [taken] holds, unless a later change replaced it meanwhile. */
    suspend fun forget(taken: Pending) = change { entries ->
        for (prefix in taken.clearedPrefixes) entries.remove(CLEARED + prefix)
        for ((key, value) in taken.values) {
            val now = entries.getProperty(key) ?: continue
            if (now == (value?.let(Base64.getEncoder()::encodeToString) ?: DELETED)) entries.remove(key)
        }
    }

    private suspend fun change(block: (Properties) -> Unit) = locked { entries ->
        val before = entries.clone()
        block(entries)
        if (entries != before) write(entries)
    }

    private suspend fun <T> locked(block: (Properties) -> T): T = withContext(Dispatchers.IO) {
        pathLocks.computeIfAbsent(path.toAbsolutePath().normalize()) { Mutex() }.withLock {
            path.parent?.let { Files.createDirectories(it) }
            val lockFile = path.resolveSibling("${path.fileName}.lock")
            FileChannel.open(lockFile, setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE), OWNER_ONLY).use { channel ->
                channel.lock().use { block(read()) }
            }
        }
    }

    private fun read(): Properties = Properties().apply {
        try {
            Files.newBufferedReader(path).use(::load)
        } catch (_: NoSuchFileException) {
            // Nothing was kept in the file yet.
        }
    }

    private fun write(entries: Properties) {
        if (entries.isEmpty) {
            Files.deleteIfExists(path)
            return
        }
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

    private companion object {
        /** A key deleted while the service was unavailable: no Base64 value has a `-`. */
        const val DELETED = "-"

        /** Names a prefix cleared while the service was unavailable; no app's key starts with a NUL. */
        const val CLEARED = "\u0000cleared:"

        val OWNER_ONLY = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))

        val pathLocks = ConcurrentHashMap<Path, Mutex>()
    }
}
