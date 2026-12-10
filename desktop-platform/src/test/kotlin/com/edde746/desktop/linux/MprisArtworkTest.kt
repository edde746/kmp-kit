package com.edde746.desktop.linux

import org.junit.Assume.assumeTrue
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MprisArtworkTest {
    private val image = Random(3).nextBytes(40_000)
    private val folder: Path = Files.createTempDirectory("artwork")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun delete() = folder.deleteRecursively()

    /** MPRIS gets a file of the bytes only this user can read, never the URL; a newer one replaces it, and none is left. */
    @Test
    fun mprisGetsAPrivateFileOfTheBytes() {
        assumeTrue("POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val directory = folder.resolve("org.example.app-artwork")
        val artwork = MprisArtwork(directory)
        val first = Path.of(URI(artwork.write(image)))
        assertContentEquals(image, Files.readAllBytes(first))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))

        val second = Path.of(URI(artwork.write(byteArrayOf(1, 2, 3))))
        assertFalse(Files.exists(first), "the earlier artwork is gone")
        assertFalse(first == second, "a new name, which clients don't take from their cache")

        artwork.clear()
        assertFalse(Files.exists(directory))
    }
}
