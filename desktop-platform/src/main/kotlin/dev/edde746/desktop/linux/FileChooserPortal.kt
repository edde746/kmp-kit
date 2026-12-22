package dev.edde746.desktop.linux

import dev.edde746.desktop.FileType
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.MethodNoReply
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.matchrules.DBusMatchRuleBuilder
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The file dialogs on Linux ([dev.edde746.desktop.FileDialogs]): the desktop portal's file chooser (xdg-desktop-portal's
 * `org.freedesktop.portal.FileChooser` on the D-Bus session bus, which every Flatpak may talk to). The dialog is the
 * desktop's own, outside any sandbox, so it shows the user's real folders; inside a Flatpak ([Flatpak.sandboxed]) what
 * the user picks is shared with the sandbox, through the document portal (`/run/user/<uid>/doc/…`, kept across
 * restarts) unless the sandbox sees it already. Each dialog is a request: its answer comes as the `Response` signal on
 * the request's own object path, listened for before asking. One connection per dialog. The calls block until the user
 * answers, for an hour at most (a portal that never answers, its backend gone, then closes the dialog and fails): call
 * them on a thread of their own. An answer that isn't what the portal's API describes fails as an [IOException] like
 * any other portal failure.
 */
internal object FileChooserPortal {
    private const val SERVICE = "org.freedesktop.portal.Desktop"
    private const val OBJECT_PATH = "/org/freedesktop/portal/desktop"
    private const val REQUEST = "org.freedesktop.portal.Request"
    private const val ANSWER_TIMEOUT_MINUTES = 60L
    private val random = SecureRandom()

    /**
     * The open dialog over [parentWindow], titled [title]: any file, or a folder when [directory], starting in [folder]
     * where given, listing [type]'s files when given. The chosen file or folder, or null when the user cancelled or
     * [cancelled] completed first (the dialog is then closed, without waiting for the portal). Needs dbus-java: its
     * caller checks ([requireDBusJava]) before it touches this object, which fails to load without it.
     * @throws IOException when there's no session bus, no portal on it, or the portal failed or never answered.
     */
    fun open(parentWindow: String, title: String, directory: Boolean, folder: String?, type: FileType? = null, cancelled: CompletableFuture<Unit>): File? =
        request(parentWindow, title, openOptions(directory, folder, type), cancelled) { chooser, window, text, all -> chooser.OpenFile(window, text, all) }

    /** OpenFile's options: `directory`, `current_folder` (a NUL-ended byte string), and [type]'s [filterOptions]. */
    internal fun openOptions(directory: Boolean, folder: String?, type: FileType?): Map<String, Variant<*>> = buildMap {
        put("directory", Variant(directory))
        folder?.let { put("current_folder", Variant((it + "\u0000").toByteArray(), "ay")) }
        putAll(filterOptions(type))
    }

    /**
     * The save dialog over [parentWindow], titled [title], [fileName] proposed, listing [type]'s files when given. The
     * file to write exactly as the dialog answered it (the one it asked about replacing; the document portal shares that
     * name only), or null when the user cancelled or [cancelled] completed first. Whether the name gets an extension is
     * the desktop's dialog's to decide ([filterOptions]); GTK's (GNOME's portal, the GTK portal) never adds one. Needs
     * dbus-java, as [open].
     * @throws IOException when there's no session bus, no portal on it, or the portal failed or never answered.
     */
    fun save(parentWindow: String, title: String, fileName: String, type: FileType?, cancelled: CompletableFuture<Unit>): File? =
        request(parentWindow, title, saveOptions(fileName, type), cancelled) { chooser, window, text, all -> chooser.SaveFile(window, text, all) }

    /** SaveFile's options: `current_name`, and [type]'s [filterOptions]. */
    internal fun saveOptions(fileName: String, type: FileType?): Map<String, Variant<*>> =
        mapOf("current_name" to Variant(fileName)) + filterOptions(type)

    /**
     * A [type] as the dialog's filter, the one in `filters` and the `current_filter` (`(sa(us))`: a name and its glob
     * patterns, kind 0); none without a type. Each extension is two globs: as the caller spells it, then of any case, as
     * the portal's spec suggests (its globs tell case apart: `json` is `*.json`, then `*.[jJ][sS][oO][nN]`), so a file
     * of any case is listed. KDE's save dialog takes the extension it adds from the first glob without `[` (its portal
     * before Plasma 6.4 hands it the filter's globs as they are), so that is the type's first extension as spelled.
     * KDE adds it, case-sensitively, to a name that doesn't end with it (`backup.JSON` becomes `backup.JSON.json`,
     * `my.backup` becomes `my.backup.json`) unless a file has the typed name already, the name ends with a dot or the user
     * turned "Automatically select filename extension" off; it then asks before replacing the file it names.
     */
    private fun filterOptions(type: FileType?): Map<String, Variant<*>> {
        if (type == null) return emptyMap()
        val patterns = type.extensions.flatMap { listOf(glob(it, anyCase = false), glob(it, anyCase = true)).distinct() }
        val filter = PortalFilter(type.description, patterns.map { PortalPattern(UInt32(0), it) })
        return mapOf("filters" to Variant(listOf(filter), "a(sa(us))"), "current_filter" to Variant(filter, "(sa(us))"))
    }

    /**
     * The glob of files with [extension]: as spelled, or of any case (`json` is `*.[jJ][sS][oO][nN]`). A character
     * without case stays as it is, and a glob's own (`*`, `?`, `[`) matches itself.
     */
    private fun glob(extension: String, anyCase: Boolean): String = buildString {
        append("*.")
        for (c in extension) {
            val lower = c.lowercaseChar()
            val upper = c.uppercaseChar()
            when {
                anyCase && lower != upper -> append('[').append(lower).append(upper).append(']')
                c in "*?[" -> append('[').append(c).append(']')
                else -> append(c)
            }
        }
    }

    private fun request(
        parentWindow: String,
        title: String,
        options: Map<String, Variant<*>>,
        cancelled: CompletableFuture<Unit>,
        ask: (FileChooser, String, String, Map<String, Variant<*>>) -> DBusPath,
    ): File? = if (cancelled.isDone) null else try {
        DBusConnectionBuilder.forSessionBus().withShared(false).build().use { bus ->
            val token = token()
            val handle = "$OBJECT_PATH/request/${bus.uniqueName.removePrefix(":").replace('.', '_')}/$token"
            val answer = CompletableFuture<Array<Any?>>()
            val rule = DBusMatchRuleBuilder.create().withType("signal").withPath(handle).withInterface(REQUEST).withMember("Response").build()
            bus.addGenericSigHandler(rule) { signal ->
                try {
                    answer.complete(signal.parameters)
                } catch (e: DBusException) {
                    answer.completeExceptionally(e)
                }
            }.use {
                val chooser = bus.getRemoteObject(SERVICE, OBJECT_PATH, FileChooser::class.java)
                val asked = ask(chooser, parentWindow, title, options + ("handle_token" to Variant(token)))
                if (asked.path != handle) throw IOException("the portal answers on ${asked.path}, not on $handle")
                try {
                    CompletableFuture.anyOf(answer, cancelled).get(ANSWER_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                } catch (e: TimeoutException) {
                    bus.getRemoteObject(SERVICE, handle, PortalRequest::class.java).Close()
                    throw IOException("the file chooser portal didn't answer within $ANSWER_TIMEOUT_MINUTES minutes", e)
                }
                if (answer.isDone) return@use chosen(answer.get())
                // Cancelled: the dialog closes, and nothing waits for the portal to say so.
                bus.getRemoteObject(SERVICE, handle, PortalRequest::class.java).Close()
                null
            }
        }
    } catch (e: DBusException) {
        throw IOException("the file chooser portal failed: ${e.message}", e)
    } catch (e: DBusExecutionException) {
        throw IOException("the file chooser portal failed: ${e.message}", e)
    } catch (e: ExecutionException) {
        throw IOException("the file chooser portal's answer couldn't be read: ${e.cause?.message}", e)
    }

    /** A request's `handle_token`: unpredictable, as the portal's API asks, and a valid object path element. */
    private fun token(): String = "dialog_" + HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

    /**
     * The `Response` signal's arguments (`ua{sv}`): the one file chosen, null when the user cancelled.
     * @throws IOException when the portal ended the dialog otherwise, or answered anything else than its API describes.
     */
    internal fun chosen(response: Array<Any?>): File? {
        val code = response.getOrNull(0) as? UInt32 ?: throw IOException("the file chooser portal answered no response code")
        when (code.toInt()) {
            0 -> {}
            1 -> return null
            else -> throw IOException("the file chooser portal ended the dialog (${code.toInt()})")
        }
        val results = response.getOrNull(1) as? Map<*, *> ?: throw IOException("the file chooser portal answered no results")
        val uri = when (val uris = (results["uris"] as? Variant<*>)?.value) {
            is List<*> -> uris.firstOrNull()
            is Array<*> -> uris.firstOrNull()
            else -> null
        } as? String ?: throw IOException("the file chooser portal answered no file")
        return try {
            File(URI(uri))
        } catch (e: URISyntaxException) {
            throw IOException("the file chooser portal answered a URI that doesn't parse", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("the file chooser portal answered a URI that is no file", e)
        }
    }
}

/** xdg-desktop-portal's file chooser: each method starts a request and returns its object path. */
@Suppress("FunctionName")
@DBusInterfaceName("org.freedesktop.portal.FileChooser")
internal interface FileChooser : DBusInterface {
    fun OpenFile(parentWindow: String, title: String, options: Map<String, @JvmSuppressWildcards Variant<*>>): DBusPath

    fun SaveFile(parentWindow: String, title: String, options: Map<String, @JvmSuppressWildcards Variant<*>>): DBusPath
}

/** A portal request: [Close] ends its dialog with no answer; nothing waits for its reply. */
@Suppress("FunctionName")
@DBusInterfaceName("org.freedesktop.portal.Request")
internal interface PortalRequest : DBusInterface {
    @MethodNoReply
    fun Close()
}

/** One of OpenFile's filters (`(sa(us))`): its [name] as the dialog lists it, and its [patterns]. */
internal class PortalFilter(
    @field:Position(0) @JvmField val name: String,
    @field:Position(1) @JvmField val patterns: List<PortalPattern>,
) : Struct()

/** A filter's pattern (`(us)`): [kind] 0 for a glob, 1 for a MIME type, and the [pattern]. */
internal class PortalPattern(
    @field:Position(0) @JvmField val kind: UInt32,
    @field:Position(1) @JvmField val pattern: String,
) : Struct()
