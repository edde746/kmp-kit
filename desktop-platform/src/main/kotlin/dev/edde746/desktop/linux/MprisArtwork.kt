package dev.edde746.desktop.linux

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries

/**
 * The artwork MPRIS shows, as a private file: an artwork URL can carry the user's key for a service, and every client on
 * the bus would read it in `mpris:artUrl`. The bytes are fetched in-process and written into a directory only this
 * user can enter (0700, each file 0600), one file at a time: [write] replaces the last one, [clear] takes it away. One
 * thread uses it (the mpris thread).
 *
 * The directory is `<runtime>/<app id>-artwork` under the user's runtime directory ([runtime], `$XDG_RUNTIME_DIR`:
 * memory-backed, the user's alone, gone at logout), used only when it is a directory this user owns. Without a runtime
 * directory it is a new directory of a name nobody can guess under [temporary] (the system's shared temporary
 * directory), made private as it is made: nothing another user made there is used or changed.
 */
internal class MprisArtwork(private val runtime: Path?, private val temporary: Path, private val appId: String) {
    private var directory: Path? = null
    private var current: Path? = null
    private var written = 0

    /** Writes [bytes] as the artwork now, removing the previous file; the `file://` URI for `mpris:artUrl`. */
    fun write(bytes: ByteArray): String {
        val directory = directory ?: open().also { directory = it }
        // A new name for every image: clients cache an artUrl's image by its URL.
        var file: Path
        do file = directory.resolve("artwork-${ProcessHandle.current().pid()}-${++written}") while (Files.exists(file, NOFOLLOW_LINKS))
        Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE))
        Files.write(file, bytes)
        current?.deleteIfExists()
        current = file
        return file.toUri().toString()
    }

    /** No artwork: the file goes, and the directory once empty. */
    fun clear() {
        current?.deleteIfExists()
        current = null
        val directory = directory ?: return
        if (directory.listDirectoryEntries().isEmpty()) {
            directory.deleteIfExists()
            this.directory = null
        }
    }

    private fun open(): Path {
        if (runtime == null) return Files.createTempDirectory(temporary, "$appId-artwork-", PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
        val directory = runtime.resolve("$appId-artwork")
        if (!Files.exists(directory, NOFOLLOW_LINKS)) {
            Files.createDirectories(runtime)
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
        }
        check(Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.getOwner(directory, NOFOLLOW_LINKS) == Files.getOwner(runtime)) {
            "$directory isn't a directory of this user's"
        }
        return directory
    }

    companion object {
        private val OWNER_ONLY_DIRECTORY = PosixFilePermissions.fromString("rwx------")
        private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

        /**
         * The user's runtime directory as [env] has it (`$XDG_RUNTIME_DIR`), or null. In a Flatpak its
         * `app/<FLATPAK_ID>` part, which the desktop outside the sandbox sees at the same path.
         */
        fun runtimeDirectory(env: Map<String, String>): Path? {
            val runtime = env["XDG_RUNTIME_DIR"]?.takeIf { it.isNotBlank() } ?: return null
            val flatpak = env["FLATPAK_ID"]?.takeIf { it.isNotBlank() } ?: return Path.of(runtime)
            return Path.of(runtime, "app", flatpak)
        }
    }
}
