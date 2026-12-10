package dev.edde746.desktop.secrets

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.w
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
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
 *
 * Each call has the file to itself from the handing over to its own answer: every store of the path, in this process
 * or another, waits its turn (up to a minute, then the call fails with an [IOException]), so no store replays a change
 * over a newer one. A call to the Secret Service ends within D-Bus's own timeout, so a slow keyring holds the turn no
 * longer than that per change handed over. Every call takes the turn, a healthy Secret Service's too, and so creates the
 * lock file beside [fallbackFile] the first time: whether the file holds changes is only known under the lock (another
 * store may be writing one in that moment), and a call that skipped it could replay nothing yet write over a change
 * another store is handing over.
 */
public class LinuxSecretStore(
    private val service: SecretStore,
    fallbackFile: Path,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : SecretStore {
    private val file = SecretFile(fallbackFile)

    /** Whether the file holds secrets the service hasn't taken. */
    @Volatile private var fileInUse = false

    override val unprotectedFile: Path? get() = if (fileInUse) file.path else null

    override suspend fun get(key: String): ByteArray? = call({ service.get(key) }) { get(key) }

    override suspend fun put(key: String, value: ByteArray): Unit = call({ service.put(key, value) }) { put(key, value) }

    override suspend fun delete(key: String): Unit = call({ service.delete(key) }) { delete(key) }

    override suspend fun deleteAll(prefix: String): Unit = call({ service.deleteAll(prefix) }) { deleteAll(prefix) }

    /**
     * [inService] once the service has taken the file's changes; [inFile] while the service is unavailable. Other
     * failures of the service fail the call. The whole call is one turn of the file.
     */
    private suspend fun <T> call(inService: suspend () -> T, inFile: suspend SecretFile.Turn.() -> T): T = file.turn {
        try {
            reconcile(this)
            inService()
        } catch (e: SecretServiceUnavailableException) {
            if (!fileInUse) log.w(TAG, e) { "No Secret Service: secrets are kept unencrypted in ${file.path}, readable by this user alone" }
            fileInUse = true
            inFile()
        }
    }

    /** Hands the service the file's changes, cleared prefixes first (a value in the file was written after them). */
    private suspend fun reconcile(turn: SecretFile.Turn) {
        val pending = turn.pending()
        if (pending.isEmpty()) {
            fileInUse = false
            return
        }
        for (prefix in pending.clearedPrefixes) service.deleteAll(prefix)
        for ((key, value) in pending.values) if (value == null) service.delete(key) else service.put(key, value)
        turn.clear()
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
 * over it), so a crash leaves the old or the new file; deleted once empty. A file that can't be read or written fails
 * the call.
 *
 * The file is used in [turn]s: one holds the path's lock within this process, then the lock on `<name>.lock` other
 * processes see too, always in that order, for as long as its block runs.
 */
internal class SecretFile(val path: Path, private val lockWaitMillis: Long = LOCK_WAIT_MILLIS) {
    /** What the file holds: the cleared prefixes, and per key its value or null for deleted. */
    class Pending(val clearedPrefixes: Set<String>, val values: Map<String, ByteArray?>) {
        fun isEmpty() = clearedPrefixes.isEmpty() && values.isEmpty()
    }

    /**
     * Runs [block] with the file to itself: no other [SecretFile] of the path, in this process or another, reads or
     * changes it meanwhile. Waits at most [lockWaitMillis] for each lock, then fails with an [IOException]. [block] runs
     * on [Dispatchers.IO].
     */
    suspend fun <T> turn(block: suspend Turn.() -> T): T {
        val inProcess = pathLocks.computeIfAbsent(path.toAbsolutePath().normalize()) { Mutex() }
        // Set as the lock is got, inside the wait: a timeout can still end the wait after that, and then the lock is
        // released below like any other.
        var held = false
        try {
            withTimeoutOrNull(lockWaitMillis) {
                inProcess.lock()
                held = true
            }
            if (!held) throw IOException("$path: another use of it in this process took over $lockWaitMillis ms")
            val lockFile = path.resolveSibling("${path.fileName}.lock")
            // Opened and closed in one context: a channel handed back out of one could be lost to a cancellation.
            return withContext(Dispatchers.IO) {
                path.parent?.let { Files.createDirectories(it) }
                FileChannel.open(lockFile, setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE), OWNER_ONLY).use { channel ->
                    lockAcross(channel).use { Turn(read()).block() }
                }
            }
        } finally {
            if (held) inProcess.unlock()
        }
    }

    /** The lock other processes see on [channel], polled so the wait is bounded; on [Dispatchers.IO], where [turn] is. */
    private suspend fun lockAcross(channel: FileChannel): FileLock {
        val deadline = System.nanoTime() + lockWaitMillis * 1_000_000
        while (true) {
            channel.tryLock()?.let { return it }
            if (System.nanoTime() - deadline >= 0) throw IOException("$path: another process held it for over $lockWaitMillis ms")
            delay(LOCK_POLL_MILLIS)
        }
    }

    /** The file during one [turn]: its entries as read at the start, each change written through at once. */
    inner class Turn internal constructor(private var entries: Properties) {
        /** The value [key] was given here, or null: deleted here, under a prefix cleared here, or never written here. */
        fun get(key: String): ByteArray? = entries.getProperty(key)?.takeIf { it != DELETED }?.let(Base64.getDecoder()::decode)

        suspend fun put(key: String, value: ByteArray) = change { it.setProperty(key, Base64.getEncoder().encodeToString(value)) }

        suspend fun delete(key: String) = change { it.setProperty(key, DELETED) }

        suspend fun deleteAll(prefix: String) = change { changed ->
            changed.keys.removeIf { (it as String).startsWith(prefix) && !it.startsWith(CLEARED) }
            changed.setProperty(CLEARED + prefix, "")
        }

        fun pending(): Pending {
            val names = entries.stringPropertyNames()
            return Pending(
                clearedPrefixes = names.filter { it.startsWith(CLEARED) }.mapTo(mutableSetOf()) { it.removePrefix(CLEARED) },
                values = names.filterNot { it.startsWith(CLEARED) }.associateWith { name ->
                    entries.getProperty(name).takeIf { it != DELETED }?.let(Base64.getDecoder()::decode)
                },
            )
        }

        /** Drops every change: the service has taken them. */
        suspend fun clear() = change { it.clear() }

        private suspend fun change(block: (Properties) -> Unit) {
            val changed = entries.clone() as Properties
            block(changed)
            if (changed == entries) return
            withContext(Dispatchers.IO) { write(changed) }
            entries = changed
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

    internal companion object {
        /** A key deleted while the service was unavailable: no Base64 value has a `-`. */
        const val DELETED = "-"

        /** Names a prefix cleared while the service was unavailable; no app's key starts with a NUL. */
        const val CLEARED = "\u0000cleared:"

        /** How long a turn waits for another use of the file to end. */
        const val LOCK_WAIT_MILLIS = 60_000L
        const val LOCK_POLL_MILLIS = 20L

        val OWNER_ONLY = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))

        val pathLocks = ConcurrentHashMap<Path, Mutex>()
    }
}
