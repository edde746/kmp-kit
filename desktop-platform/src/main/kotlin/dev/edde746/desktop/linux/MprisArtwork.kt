package dev.edde746.desktop.linux

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeBytes

/**
 * The artwork MPRIS shows, as a file only this user can read (0600) in a new directory only this user can enter (0700)
 * under [parent]: one at a time, on one thread. Every artwork has a URI of its own, since clients cache images by it.
 */
internal class MprisArtwork(private val parent: Path, private val appId: String) {
    private var directory: Path? = null

    /** Writes [bytes] as the artwork, in place of the last; the `file://` URI for `mpris:artUrl`. */
    fun write(bytes: ByteArray): String {
        clear()
        Files.createDirectories(parent)
        val directory = Files.createTempDirectory(parent, "$appId-artwork-", PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
        this.directory = directory
        val file = Files.createFile(directory.resolve(FILE), PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE))
        file.writeBytes(bytes)
        return file.toUri().toString()
    }

    /** Deletes the artwork, if there is one. */
    fun clear() {
        val old = directory ?: return
        directory = null
        old.resolve(FILE).deleteIfExists()
        old.deleteIfExists()
    }

    companion object {
        private const val FILE = "artwork"
        private val OWNER_ONLY_DIRECTORY = PosixFilePermissions.fromString("rwx------")
        private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

        /**
         * The user's runtime directory as [env] has it (`$XDG_RUNTIME_DIR`: in memory, gone at logout), or null. In a
         * Flatpak its `app/<FLATPAK_ID>` part, which the desktop outside the sandbox sees at the same path.
         */
        fun runtimeDirectory(env: Map<String, String>): Path? {
            val runtime = env["XDG_RUNTIME_DIR"]?.takeIf { it.isNotBlank() } ?: return null
            val flatpak = env["FLATPAK_ID"]?.takeIf { it.isNotBlank() } ?: return Path.of(runtime)
            return Path.of(runtime, "app", flatpak)
        }
    }
}
