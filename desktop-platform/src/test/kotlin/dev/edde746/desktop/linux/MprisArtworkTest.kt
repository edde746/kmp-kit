package dev.edde746.desktop.linux

import org.junit.Assume.assumeTrue
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MprisArtworkTest {
    private val image = Random(3).nextBytes(40_000)
    private val folder: Path = Files.createTempDirectory("artwork")

    @BeforeTest
    fun posixOnly() = assumeTrue("POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun delete() = folder.deleteRecursively()

    /** MPRIS gets a file of the bytes only this user can read, never the URL; a newer one replaces it, and none is left. */
    @Test
    fun mprisGetsAPrivateFileOfTheBytes() {
        val runtime = folder.resolve("runtime") // made on first use
        val artwork = MprisArtwork(runtime, "org.example.app")
        val first = Path.of(URI(artwork.write(image)))
        assertContentEquals(image, Files.readAllBytes(first))
        assertEquals(runtime, first.parent.parent)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.parent)))

        val second = Path.of(URI(artwork.write(byteArrayOf(1, 2, 3))))
        assertFalse(Files.exists(first), "the earlier artwork is gone")
        assertNotEquals(first, second, "a new name, which clients don't take from their cache")

        artwork.clear()
        assertEquals(emptyList(), runtime.listDirectoryEntries(), "nothing is left")
    }

    /**
     * The parent may be the shared temporary directory: the artwork goes into a new directory, never into one another
     * user could have made there.
     */
    @Test
    fun noDirectoryAlreadyThereIsUsedOrChanged() {
        val planted = Files.createDirectory(folder.resolve("org.example.app-artwork"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx")))
        Files.setPosixFilePermissions(planted, PosixFilePermissions.fromString("rwxrwxrwx"))
        val first = Path.of(URI(MprisArtwork(folder, "org.example.app").write(image)))
        val second = Path.of(URI(MprisArtwork(folder, "org.example.app").write(image)))
        assertNotEquals(planted, first.parent)
        assertNotEquals(first.parent, second.parent, "a name nobody can guess")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.parent)))
        assertEquals("rwxrwxrwx", PosixFilePermissions.toString(Files.getPosixFilePermissions(planted)), "left as it was")
        assertTrue(Files.list(planted).use { it.count() } == 0L)
    }
}
