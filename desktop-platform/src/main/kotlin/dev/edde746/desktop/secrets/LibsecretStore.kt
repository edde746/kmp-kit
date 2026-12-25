package dev.edde746.desktop.secrets

import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.linux.Flatpak
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path

/**
 * [SecretStore] on Linux: the freedesktop Secret Service (GNOME Keyring, KWallet, KeePassXC) through libsecret, one
 * item per key in the default collection, with the app's [schemaName] (its `xdg:schema` attribute, such as
 * `org.example.App.Secret`) and the key as its `key` attribute, labelled [label] of the key (what the keyring's
 * window lists). The service keeps the items encrypted and unlocks the collection with the user's login.
 *
 * Inside a Flatpak whose desktop has the Secret portal, libsecret keeps the items in an encrypted file of the sandbox
 * instead, whose key the portal gives it.
 *
 * libsecret is loaded on first use. Without it, without a Secret Service on the D-Bus session bus, or without a default
 * collection to store in, calls fail with a [SecretServiceUnavailableException] ([LinuxSecretStore] then keeps the
 * secrets in a file). Every other failure is an [IllegalStateException]: a service that doesn't answer, a locked
 * item whose unlock prompt the user dismissed, or a portal that keeps the key of a file that is there.
 */
public class LibsecretStore(private val schemaName: String, private val label: (key: String) -> String) : SecretStore {
    private val schema: MemorySegment by lazy { api.schema(schemaName, flags = 0) }

    /**
     * [schema] for searches by the key alone. gnome-keyring tells the items of a keyring it started with locked (a
     * login without a password) under another schema name, so a search for the app's own misses them until it is
     * unlocked. Other apps' items with the same key match too.
     */
    private val anySchema: MemorySegment by lazy { api.schema(schemaName, SCHEMA_DONT_MATCH_NAME) }

    /**
     * The error of a store that found no default collection, after the user declined to create one. libsecret would ask
     * again at every store: the next ones fail with it unasked, for the life of the process. Under [lock].
     */
    private var noCollection: GLibError? = null

    override suspend fun get(key: String): ByteArray? = call { arena -> find(arena, key) }

    override suspend fun getCertain(key: String): ByteArray? = call { arena ->
        val value = find(arena, key)
        // Not every service finds what a locked keyring holds.
        check(value != null || !defaultCollection(arena, unlock = false)) { "libsecret lookup: the keyring is locked: it may hold $key" }
        value
    }

    private fun find(arena: Arena, key: String): ByteArray? {
        lookup(arena, key)?.let { return it }
        // A dismissed unlock prompt ends the lookup like a missing item, without an error.
        check(search(arena, key, flags = 0).isEmpty()) { "libsecret lookup: the keyring holds $key but didn't unlock it" }
        return if (unlock(arena, key)) lookup(arena, key) else null
    }

    /**
     * Has the user unlock the locked items [anySchema] finds for [key], asking once; false without any. Fails when the
     * user declines.
     */
    private fun unlock(arena: Arena, key: String): Boolean {
        if (!anyLocked(arena, key)) return false
        api.free(items(arena, anySchema, key, SEARCH_ALL or SEARCH_UNLOCK))
        check(!anyLocked(arena, key)) { "libsecret unlock: the keyring holds $key but didn't unlock it" }
        return true
    }

    private fun anyLocked(arena: Arena, key: String): Boolean = api.anyLocked(items(arena, anySchema, key, SEARCH_ALL))

    /**
     * Whether the default collection is locked, after having the user [unlock] it. False inside a Flatpak, where
     * libsecret keeps the secrets in a file of its own.
     */
    private fun defaultCollection(arena: Arena, unlock: Boolean): Boolean {
        if (Flatpak.sandboxed) return false
        val error = arena.allocate(ADDRESS)
        val service = api.service.invokeWithArguments(0, MemorySegment.NULL, error) as MemorySegment
        api.check("service", error)
        try {
            val collection = api.collection.invokeWithArguments(service, arena.utf8("default"), 0, MemorySegment.NULL, error) as MemorySegment
            api.check("collection", error)
            if (collection.address() == 0L) return false
            try {
                if (unlock && api.collectionLocked.int(collection) != 0) {
                    // A GList of the collection alone.
                    val list = arena.allocate(3 * ADDRESS.byteSize(), ADDRESS.byteAlignment()).apply { set(ADDRESS, 0, collection) }
                    api.unlock.invokeWithArguments(service, list, MemorySegment.NULL, MemorySegment.NULL, error)
                    api.check("unlock", error)
                }
                return api.collectionLocked.int(collection) != 0
            } finally {
                api.unref(collection)
            }
        } finally {
            api.unref(service)
        }
    }

    private fun lookup(arena: Arena, key: String): ByteArray? {
        val error = arena.allocate(ADDRESS)
        val value = api.lookup.invokeWithArguments(schema, MemorySegment.NULL, error, arena.utf8(ATTRIBUTE), arena.utf8(key), MemorySegment.NULL) as MemorySegment
        api.check("lookup", error)
        if (value.address() == 0L) return null
        return try {
            val length = arena.allocate(JAVA_LONG)
            val bytes = api.valueGet.invokeWithArguments(value, length) as MemorySegment
            val size = length.get(JAVA_LONG, 0)
            if (size == 0L) ByteArray(0) else bytes.reinterpret(size).toArray(JAVA_BYTE)
        } finally {
            api.valueUnref.invokeWithArguments(value)
        }
    }

    override suspend fun put(key: String, value: ByteArray): Unit = call { arena ->
        noCollection?.let { throw Refused(STORE, it) }
        // A zero-length value still needs a valid pointer.
        val data = arena.allocate(maxOf(value.size, 1).toLong()).copyFrom(MemorySegment.ofArray(value))
        val secret = api.valueNew.invokeWithArguments(data, value.size.toLong(), arena.utf8(CONTENT_TYPE)) as MemorySegment
        try {
            val error = arena.allocate(ADDRESS)
            api.store.invokeWithArguments(
                schema, MemorySegment.NULL, arena.utf8(label(key)), secret, MemorySegment.NULL, error,
                arena.utf8(ATTRIBUTE), arena.utf8(key), MemorySegment.NULL,
            )
            api.take(error)?.let {
                if (isNoCollection(STORE, it)) noCollection = it
                throw Refused(STORE, it)
            }
        } finally {
            api.valueUnref.invokeWithArguments(secret)
        }
    }

    override suspend fun delete(key: String): Unit = call { arena ->
        if (!unlock(arena, key)) check(!defaultCollection(arena, unlock = false)) { "libsecret clear: the keyring is locked: it may hold $key" }
        remove(arena, key) { true }
    }

    override suspend fun deleteAll(prefix: String): Unit = call { arena ->
        check(!defaultCollection(arena, unlock = true)) { "libsecret clear: the keyring is locked: it may hold $prefix…" }
        remove(arena, null) { it.startsWith(prefix) }
    }

    /**
     * Removes the items [search] finds for [key] whose key is [doomed]. libsecret's clear skips locked items and
     * reports nothing, so one that is left fails the call.
     */
    private fun remove(arena: Arena, key: String?, doomed: (String) -> Boolean) {
        val found = search(arena, key, SEARCH_ALL).filterTo(mutableSetOf(), doomed)
        if (found.isEmpty()) return
        for (item in found) {
            val error = arena.allocate(ADDRESS)
            api.clear.invokeWithArguments(schema, MemorySegment.NULL, error, arena.utf8(ATTRIBUTE), arena.utf8(item), MemorySegment.NULL)
            api.check("clear", error)
        }
        val left = search(arena, key, SEARCH_ALL).filterTo(mutableSetOf(), doomed)
        check(left.isEmpty()) { "libsecret clear: the keyring still holds $left: it wasn't unlocked" }
    }

    /** The keys of the schema's items: [key]'s, or every one for null. Without [SEARCH_ALL] in [flags] the first. */
    private fun search(arena: Arena, key: String?, flags: Int): List<String> {
        return api.keys(items(arena, schema, key, flags))
    }

    /** The `GList` of items [by] a schema finds for [key], every one of its for null: the caller's to free. */
    private fun items(arena: Arena, by: MemorySegment, key: String?, flags: Int): MemorySegment {
        val error = arena.allocate(ADDRESS)
        // The attributes end at the first NULL name: none given finds every item.
        val attribute = if (key == null) MemorySegment.NULL else arena.utf8(ATTRIBUTE)
        val value = if (key == null) MemorySegment.NULL else arena.utf8(key)
        val items = api.search.invokeWithArguments(by, flags, MemorySegment.NULL, error, attribute, value, MemorySegment.NULL) as MemorySegment
        api.check("search", error)
        return items
    }

    /**
     * Runs [block] off the caller's thread, one call at a time. libsecret keeps its session with the service for the
     * life of the process, so one that restarted (KeePassXC opened again) refuses every call: [block] then runs once
     * more over a new session.
     */
    private suspend fun <T> call(block: (Arena) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                try {
                    Arena.ofConfined().use(block)
                } catch (e: Refused) {
                    if (!sessionGone(e.error)) throw e
                    api.disconnect.invokeWithArguments()
                    Arena.ofConfined().use(block)
                }
            } catch (e: Refused) {
                throw libsecretFailure(e.operation, e.error)
            }
        }
    }

    /** libsecret's [operation] ended with [error]; [call] says what that means. */
    private class Refused(val operation: String, val error: GLibError) : Exception(error.message)

    private companion object {
        private const val ATTRIBUTE = "key"
        private const val CONTENT_TYPE = "application/octet-stream"

        // SecretSearchFlags.
        private const val SEARCH_ALL = 1 shl 1
        private const val SEARCH_UNLOCK = 1 shl 2

        /** SecretSchemaFlags. */
        private const val SCHEMA_DONT_MATCH_NAME = 1 shl 1

        private val lock = Mutex()

        // Retried on the next call if loading fails, so every call reports the same clear error.
        private val api by lazy { Api() }

        private fun Arena.utf8(text: String): MemorySegment = allocateFrom(text)
    }

    /** The libsecret, GLib and GObject functions. */
    private class Api {
        private val libsecret = load("libsecret-1.so.0")
        private val glib = load("libglib-2.0.so.0")
        private val gobject = load("libgobject-2.0.so.0")

        // The variadic tails are the attributes: name, value, …, NULL.
        private val schemaNew = libsecret.bind("secret_schema_new", ADDRESS, listOf(ADDRESS, JAVA_INT), listOf(ADDRESS, JAVA_INT, ADDRESS))
        // The two *_binary_sync functions need libsecret 0.19 or newer: an older one fails here, with that hint.
        val store = libsecret.bind(
            "secret_password_store_binary_sync", JAVA_INT,
            listOf(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS), listOf(ADDRESS, ADDRESS, ADDRESS),
        )
        val lookup = libsecret.bind("secret_password_lookup_binary_sync", ADDRESS, listOf(ADDRESS, ADDRESS, ADDRESS), listOf(ADDRESS, ADDRESS, ADDRESS))
        val clear = libsecret.bind("secret_password_clear_sync", JAVA_INT, listOf(ADDRESS, ADDRESS, ADDRESS), listOf(ADDRESS, ADDRESS, ADDRESS))
        // libsecret 0.19 as well.
        val search = libsecret.bind("secret_password_search_sync", ADDRESS, listOf(ADDRESS, JAVA_INT, ADDRESS, ADDRESS), listOf(ADDRESS, ADDRESS, ADDRESS))
        private val retrievableAttributes = libsecret.bind("secret_retrievable_get_attributes", ADDRESS, listOf(ADDRESS))
        private val itemType = libsecret.bind("secret_item_get_type", JAVA_LONG, emptyList())
        private val itemLocked = libsecret.bind("secret_item_get_locked", JAVA_INT, listOf(ADDRESS))
        val service = libsecret.bind("secret_service_get_sync", ADDRESS, listOf(JAVA_INT, ADDRESS, ADDRESS))
        val disconnect = libsecret.bind("secret_service_disconnect", null, emptyList())
        val collection = libsecret.bind("secret_collection_for_alias_sync", ADDRESS, listOf(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
        val collectionLocked = libsecret.bind("secret_collection_get_locked", JAVA_INT, listOf(ADDRESS))
        val unlock = libsecret.bind("secret_service_unlock_sync", JAVA_INT, listOf(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        val valueNew = libsecret.bind("secret_value_new", ADDRESS, listOf(ADDRESS, JAVA_LONG, ADDRESS))
        val valueGet = libsecret.bind("secret_value_get", ADDRESS, listOf(ADDRESS, ADDRESS))
        val valueUnref = libsecret.bind("secret_value_unref", null, listOf(ADDRESS))
        private val errorFree = glib.bind("g_error_free", null, listOf(ADDRESS))
        private val quarkToString = glib.bind("g_quark_to_string", ADDRESS, listOf(JAVA_INT))
        private val hashTableLookup = glib.bind("g_hash_table_lookup", ADDRESS, listOf(ADDRESS, ADDRESS))
        private val hashTableUnref = glib.bind("g_hash_table_unref", null, listOf(ADDRESS))
        private val listFree = glib.bind("g_list_free", null, listOf(ADDRESS))
        private val objectUnref = gobject.bind("g_object_unref", null, listOf(ADDRESS))
        private val isA = gobject.bind("g_type_check_instance_is_a", JAVA_INT, listOf(ADDRESS, JAVA_LONG))
        private val attributeName = Arena.global().allocateFrom(ATTRIBUTE)

        /** A schema with one string attribute, `key`. Kept for the life of the process. */
        fun schema(name: String, flags: Int): MemorySegment {
            val arena = Arena.global()
            // One SECRET_SCHEMA_ATTRIBUTE_STRING attribute.
            val schema = schemaNew.invokeWithArguments(arena.allocateFrom(name), flags, arena.allocateFrom(ATTRIBUTE), 0, MemorySegment.NULL) as MemorySegment
            check(schema.address() != 0L) { "secret_schema_new failed" }
            return schema
        }

        /** The `key` attribute of each item of [items] (a search's `GList` of `SecretRetrievable`), which it frees. */
        fun keys(items: MemorySegment): List<String> {
            val keys = mutableListOf<String>()
            each(items) { item ->
                val attributes = retrievableAttributes.invokeWithArguments(item) as MemorySegment
                val key = hashTableLookup.invokeWithArguments(attributes, attributeName) as MemorySegment
                if (key.address() != 0L) keys += key.text()
                hashTableUnref.invokeWithArguments(attributes)
            }
            return keys
        }

        /** Whether one of [items] is locked (a service's; those of libsecret's own file never are). Frees them. */
        fun anyLocked(items: MemorySegment): Boolean {
            val type = itemType.invokeWithArguments() as Long
            var locked = false
            each(items) { if (isA.int(it, type) != 0 && itemLocked.int(it) != 0) locked = true }
            return locked
        }

        fun free(items: MemorySegment): Unit = each(items) {}

        fun unref(instance: MemorySegment) {
            objectUnref.invokeWithArguments(instance)
        }

        /** Hands [use] each item of the `GList` [items] and frees it, then the list. */
        private fun each(items: MemorySegment, use: (MemorySegment) -> Unit) {
            var node = items
            while (node.address() != 0L) {
                // GList: gpointer data; GList *next; GList *prev.
                val link = node.reinterpret(3 * ADDRESS.byteSize())
                val item = link.get(ADDRESS, 0)
                use(item)
                unref(item)
                node = link.get(ADDRESS, ADDRESS.byteSize())
            }
            listFree.invokeWithArguments(items)
        }

        /** Throws if the call set its `GError **` ([slot]). */
        fun check(operation: String, slot: MemorySegment) {
            take(slot)?.let { throw Refused(operation, it) }
        }

        /** The error a call left in its `GError **` ([slot]), freed; null for none. */
        fun take(slot: MemorySegment): GLibError? {
            val error = slot.get(ADDRESS, 0)
            if (error.address() == 0L) return null
            // GError: GQuark domain; gint code; gchar *message.
            val gError = error.reinterpret(16)
            val domain = (quarkToString.invokeWithArguments(gError.get(JAVA_INT, 0)) as MemorySegment).text()
            val code = gError.get(JAVA_INT, 4)
            val message = gError.get(ADDRESS, 8).text()
            errorFree.invokeWithArguments(error)
            return GLibError(domain, code, message)
        }

        private fun MemorySegment.text(): String = if (address() == 0L) "" else reinterpret(Long.MAX_VALUE).getString(0)

        private fun load(library: String): SymbolLookup = try {
            SymbolLookup.libraryLookup(library, Arena.global())
        } catch (e: IllegalArgumentException) {
            throw SecretServiceUnavailableException("$library is missing: install libsecret (libsecret-1-0 on Debian and Ubuntu)", e)
        }

        private fun SymbolLookup.bind(
            name: String,
            result: MemoryLayout?,
            fixed: List<MemoryLayout>,
            variadic: List<MemoryLayout> = emptyList(),
        ): MethodHandle {
            val arguments = (fixed + variadic).toTypedArray()
            val descriptor = if (result == null) FunctionDescriptor.ofVoid(*arguments) else FunctionDescriptor.of(result, *arguments)
            val options = if (variadic.isEmpty()) emptyArray() else arrayOf(Linker.Option.firstVariadicArg(fixed.size))
            return try {
                bind(name, descriptor, *options)
            } catch (e: NoSuchElementException) {
                throw IllegalStateException("$name is missing: libsecret 0.19 or newer is needed", e)
            }
        }
    }
}

/** A `GError`: its domain's quark by name, and the code in that domain's enum. */
internal class GLibError(val domain: String, val code: Int, val message: String)

/**
 * What a libsecret [operation]'s [error] means: a [SecretServiceUnavailableException] when there is no Secret Service,
 * which [LinuxSecretStore] answers from its file; an [IllegalStateException] for anything else, above all a service
 * that is there but slow or cut off (NO_REPLY, TIMED_OUT, CLOSED), whose secrets mustn't read as absent.
 *
 * Without a session bus address GLib asks `dbus-launch` for one, so a system without a bus also fails with that
 * program missing (`g-exec-error-quark`) or failing (`g-spawn-exit-error-quark`, its exit status as the code), or with
 * no machine id to give it (`g-file-error-quark`).
 *
 * Inside a Flatpak, FAILED is also the Secret portal's refusal of the key, as after the user dismissed the keyring's
 * unlock prompt. With a file of secrets there ([sandboxFile]) the secrets exist and the call fails; without one nothing
 * was ever stored, and the desktop may have no keyring at all.
 */
internal fun libsecretFailure(operation: String, error: GLibError, sandboxFile: Boolean = hasSandboxFile()): Exception {
    val unavailable = isNoCollection(operation, error) || when (error.domain) {
        "g-dbus-error-quark" -> error.code in NO_SERVICE
        "g-io-error-quark" -> error.code in NO_BUS && !(sandboxFile && error.code == G_IO_ERROR_FAILED)
        "g-exec-error-quark" -> error.code == G_SPAWN_ERROR_NOENT
        "g-spawn-exit-error-quark" -> true
        "g-file-error-quark" -> error.code == G_FILE_ERROR_NOENT
        else -> false
    }
    return if (unavailable) {
        SecretServiceUnavailableException(
            "No usable Secret Service (org.freedesktop.secrets) on the D-Bus session bus: GNOME Keyring, KWallet or " +
                "KeePassXC must be running with a default collection. libsecret $operation: ${error.message}",
        )
    } else {
        IllegalStateException("libsecret $operation failed (${error.domain} ${error.code}): ${error.message}")
    }
}

/**
 * Whether [error] says there is no default collection, which only storing needs: what libsecret's `on_store_create`
 * takes for it, and ends with once the user has declined to create one.
 */
private fun isNoCollection(operation: String, error: GLibError): Boolean = operation == STORE && when (error.domain) {
    "secret-error" -> error.code == SECRET_ERROR_NO_SUCH_OBJECT
    "g-dbus-error-quark" -> error.code == G_DBUS_ERROR_UNKNOWN_METHOD || error.code == G_DBUS_ERROR_UNKNOWN_OBJECT
    else -> false
}

/**
 * Whether [error] says that the service libsecret had its session with is gone: its connection's name is no longer on
 * the bus, or one that started again doesn't know the session (gnome-keyring: "The session does not exist", an error of
 * its own, which GLib gives as DBUS_ERROR). A missing service answers alike, and refuses the second call as fast.
 */
internal fun sessionGone(error: GLibError): Boolean = when (error.domain) {
    "g-dbus-error-quark" -> error.code == G_DBUS_ERROR_SERVICE_UNKNOWN || error.code == G_DBUS_ERROR_NAME_HAS_NO_OWNER
    "g-io-error-quark" -> error.code == G_IO_ERROR_DBUS_ERROR && "session" in error.message
    else -> false
}

/** Whether libsecret has stored secrets in its file inside a Flatpak (secret-file-backend.c's default path). */
private fun hasSandboxFile(): Boolean {
    if (!Flatpak.sandboxed) return false
    val data = System.getenv("XDG_DATA_HOME")?.ifEmpty { null } ?: "${System.getProperty("user.home")}/.local/share"
    return Files.exists(Path.of(data, "keyrings", "default.keyring"))
}

private const val STORE = "store"

/** SecretError (secret-types.h). */
private const val SECRET_ERROR_NO_SUCH_OBJECT = 3

/** GDBusError (gioenums.h). */
private const val G_DBUS_ERROR_SERVICE_UNKNOWN = 2
private const val G_DBUS_ERROR_NAME_HAS_NO_OWNER = 3
private const val G_DBUS_ERROR_UNKNOWN_METHOD = 19
private const val G_DBUS_ERROR_UNKNOWN_OBJECT = 41

/** GSpawnError (gspawn.h). */
private const val G_SPAWN_ERROR_NOENT = 8

/** GFileError (gfileutils.h). */
private const val G_FILE_ERROR_NOENT = 4

/**
 * GDBusError (gioenums.h): SERVICE_UNKNOWN, NAME_HAS_NO_OWNER, and the service's activation failing (SPAWN_EXEC_FAILED
 * through SPAWN_FILE_INVALID, without SPAWN_FORK_FAILED: that is a system short of resources).
 */
private val NO_SERVICE: Set<Int> = setOf(G_DBUS_ERROR_SERVICE_UNKNOWN, G_DBUS_ERROR_NAME_HAS_NO_OWNER, 23) + (25..33)

private const val G_IO_ERROR_FAILED = 0
private const val G_IO_ERROR_DBUS_ERROR = 36

/**
 * GIOErrorEnum (gioenums.h): NOT_FOUND and CONNECTION_REFUSED, no bus on its socket; FAILED, no address for one (no X11
 * display to autolaunch it on) or no way to authenticate with it.
 */
private val NO_BUS: Set<Int> = setOf(G_IO_ERROR_FAILED, 1, 39)
