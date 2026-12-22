package dev.edde746.desktop.linux

import dev.edde746.desktop.FileType
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.bin.TestBus
import org.freedesktop.dbus.connections.base.AbstractConnectionBase
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileChooserPortalTest {
    private fun answer(code: Any?, vararg uris: String): Array<Any?> = arrayOf(code, mapOf("uris" to Variant(uris.toList(), "as")))

    @Test
    fun theChosenFileAndACancelComeBackAsTheyAre() {
        assertEquals(File("/home/user/Documents/notes export.json"), FileChooserPortal.chosen(answer(UInt32(0), "file:///home/user/Documents/notes%20export.json")))
        assertNull(FileChooserPortal.chosen(answer(UInt32(1))))
    }

    @Test
    fun anAnswerTheApiDoesntDescribeFailsLikeAnyPortalFailure() {
        // A caller handles a portal failure as an IOException; anything else used to end the dialog's thread with no
        // answer at all.
        val malformed = listOf(
            arrayOf<Any?>(),
            arrayOf<Any?>(0, mapOf<String, Variant<*>>()),
            arrayOf<Any?>(UInt32(0)),
            arrayOf<Any?>(UInt32(0), "uris"),
            answer(UInt32(0), "file:///home/user/50%.json"),
            answer(UInt32(0), "file://nas/home/user/export.json"),
            answer(UInt32(0), "https://example.com/export.json"),
            answer(UInt32(2)),
        )
        for (response in malformed) assertFailsWith<IOException>(response.contentToString()) { FileChooserPortal.chosen(response) }
    }

    /**
     * Both dialogs list a type's files: OpenFile and SaveFile get it as their only filter and the current one, each
     * extension's glob as spelled first (the one KDE's save dialog takes its extension from), then of any case; without
     * a type, no filter.
     */
    @Test
    fun aDialogOfATypeHandsThePortalItsFilter() = onPortal { portal ->
        // Two globs per extension, the second of any case (the portal's globs tell case apart): a mixed-case extension
        // and a digit, which has none, too; an extension of digits alone is one glob.
        val fonts = FileType("Fonts", listOf("ttf", "OtF", "woff2", "123"))
        val fontFilter = listOf(
            "Fonts",
            listOf("*.ttf", "*.[tT][tT][fF]", "*.OtF", "*.[oO][tT][fF]", "*.woff2", "*.[wW][oO][fF][fF]2", "*.123").map { listOf(0L, it) },
        )
        val jsonFilter = listOf("JSON", listOf(listOf(0L, "*.json"), listOf(0L, "*.[jJ][sS][oO][nN]")))

        assertNull(FileChooserPortal.open("", "Open", directory = false, folder = null, type = fonts, cancelled = CompletableFuture()))
        val open = assertNotNull(portal.asked.poll(10, TimeUnit.SECONDS))
        assertEquals("OpenFile", open.first)
        assertEquals(listOf(fontFilter), plain(open.second["filters"]))
        assertEquals(fontFilter, plain(open.second["current_filter"]))

        assertNull(FileChooserPortal.save("", "Save", "export.json", FileType("JSON", "json"), CompletableFuture()))
        val save = assertNotNull(portal.asked.poll(10, TimeUnit.SECONDS))
        assertEquals("SaveFile", save.first)
        assertEquals("export.json", plain(save.second["current_name"]))
        assertEquals(listOf(jsonFilter), plain(save.second["filters"]))
        assertEquals(jsonFilter, plain(save.second["current_filter"]))

        assertNull(FileChooserPortal.save("", "Save", "notes.txt", null, CompletableFuture()))
        val untyped = assertNotNull(portal.asked.poll(10, TimeUnit.SECONDS))
        assertEquals(setOf("current_name", "handle_token"), untyped.second.keys)
        assertTrue(Regex("dialog_[0-9a-f]{32}").matches(untyped.second.getValue("handle_token").value as String))
    }

    /**
     * The file to write is the one the dialog answered, exactly: a name without an extension (GTK's dialogs never add
     * one; KDE keeps an existing bare name, and its user may opt out) stays without it, an existing one included,
     * though no file has that name with the extension: the dialog asked about replacing that file alone.
     */
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun aSavedNameComesBackExactlyAsTheDialogAnsweredIt() = onPortal { portal ->
        val folder = Files.createTempDirectory("saved")
        try {
            val bare = folder.resolve("backup").toFile().apply { writeText("{}") }
            portal.chosen = bare.toURI().toString()
            assertEquals(bare, FileChooserPortal.save("", "Save", "backup.json", FileType("JSON", "json"), CompletableFuture()))
            portal.chosen = "file:///home/user/Documents/tortuga-2026-12-21"
            val new = FileChooserPortal.save("", "Save", "tortuga-2026-12-21.json", FileType("JSON", "json"), CompletableFuture())
            assertEquals(File("/home/user/Documents/tortuga-2026-12-21"), new)
        } finally {
            folder.deleteRecursively()
        }
    }

    /**
     * A dialog cancelled while the portal shows it (its window closing) asks the portal to close it, and returns
     * without waiting for the portal's reply: this portal's Close never returns until the test ends.
     */
    @Test
    fun aCancelledDialogIsClosedWithoutWaitingForThePortal() = onPortal(answers = false) { portal ->
        val cancelled = CompletableFuture<Unit>()
        val returned = CompletableFuture<File?>()
        thread { returned.complete(FileChooserPortal.open("", "Open", directory = false, folder = null, cancelled = cancelled)) }
        assertNotNull(portal.asked.poll(10, TimeUnit.SECONDS))
        cancelled.complete(Unit)
        assertNull(returned.get(10, TimeUnit.SECONDS))
        assertNotNull(portal.closed.poll(10, TimeUnit.SECONDS))
    }

    /**
     * Runs [block] with a fake portal on a session bus of its own; if [answers], it answers each dialog: with its
     * [Portal.chosen] file, or cancelled.
     */
    @OptIn(ExperimentalPathApi::class)
    private fun onPortal(answers: Boolean = true, block: (Portal) -> Unit) {
        val folder = Files.createTempDirectory("bus")
        val address = "unix:path=${folder.resolve("bus")}"
        val previous = System.setProperty("DBUS_SESSION_BUS_ADDRESS", address)
        try {
            TestBus(address).use {
                DBusConnectionBuilder.forAddress(address).withShared(false).build().use { bus ->
                    val portal = Portal(bus, answers)
                    bus.requestBusName("org.freedesktop.portal.Desktop")
                    bus.exportObject(portal)
                    try {
                        block(portal)
                    } finally {
                        portal.release.countDown()
                    }
                }
            }
        } finally {
            if (previous == null) System.clearProperty("DBUS_SESSION_BUS_ADDRESS") else System.setProperty("DBUS_SESSION_BUS_ADDRESS", previous)
            folder.deleteRecursively()
        }
    }

    /** A D-Bus value as plain lists, strings and numbers, however dbus-java hands its structs and arrays over. */
    private fun plain(value: Any?): Any? = when (value) {
        is Variant<*> -> plain(value.value)
        is Struct -> plain(value.parameters)
        is Array<*> -> value.map(::plain)
        is List<*> -> value.map(::plain)
        is UInt32 -> value.toLong()
        else -> value
    }

    /**
     * The desktop portal's file chooser: records each request's method and options, and when it [answers] answers it
     * with [chosen], or as a cancel without one; records each request's Close, which returns only once [release] is
     * counted down.
     */
    private class Portal(private val bus: DBusConnection, private val answers: Boolean) : FileChooser {
        val asked = LinkedBlockingQueue<Pair<String, Map<String, Variant<*>>>>()
        val closed = LinkedBlockingQueue<String>()
        val release = CountDownLatch(1)

        /** The file URI the dialogs answer; null: they are cancelled. */
        @Volatile var chosen: String? = null

        override fun OpenFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath = ask("OpenFile", options)

        override fun SaveFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath = ask("SaveFile", options)

        private fun ask(method: String, options: Map<String, Variant<*>>): DBusPath {
            val sender = AbstractConnectionBase.getCallInfo().source.removePrefix(":").replace('.', '_')
            val handle = "/org/freedesktop/portal/desktop/request/$sender/${options.getValue("handle_token").value}"
            bus.exportObject(object : Request {
                override fun Close() {
                    closed += handle
                    release.await()
                }

                override fun getObjectPath(): String = handle
            })
            asked += method to options
            // After the reply: the caller listens for the answer from before it asks.
            val response = chosen?.let { Request.Response(handle, UInt32(0), mapOf("uris" to Variant(listOf(it), "as"))) }
                ?: Request.Response(handle, UInt32(1), emptyMap())
            if (answers) thread { Thread.sleep(200); bus.sendMessage(response) }
            return DBusPath(handle)
        }

        override fun getObjectPath(): String = "/org/freedesktop/portal/desktop"
    }

    @DBusInterfaceName("org.freedesktop.portal.Request")
    interface Request : DBusInterface {
        fun Close()

        class Response(path: String, code: UInt32, results: Map<String, @JvmSuppressWildcards Variant<*>>) : DBusSignal(path, code, results)
    }
}
