package dev.edde746.desktop.secrets

import java.nio.file.Path

/**
 * The OS's protected storage for an app's small secrets (sign-in tokens): Windows Credential Manager
 * ([WindowsCredentialStore]) or the freedesktop Secret Service ([LibsecretStore], [LinuxSecretStore]). Entries are
 * scoped to the app by the names it gives the store, and to this OS user.
 *
 * Keys are short ASCII names chosen by the app, no two of which may differ only by case (Windows would keep one entry
 * for both); values are opaque bytes, of up to 18 944 bytes in every store ([WindowsCredentialStore] refuses more with
 * [IllegalArgumentException]). Calls may block on platform services, so they suspend, off the caller's thread; a store
 * is safe to call from any thread.
 */
public interface SecretStore {
    /** The value stored under [key], or null if there is none. */
    public suspend fun get(key: String): ByteArray?

    /**
     * [get] for a caller that drops something when the secret is gone: null only when there is none for certain. Where
     * the store can't tell (no Secret Service, which may answer again later; a locked keyring) it fails with an
     * [IllegalStateException].
     */
    public suspend fun getCertain(key: String): ByteArray? = get(key)

    /** Stores [value] under [key], replacing any previous value. */
    public suspend fun put(key: String, value: ByteArray)

    /** Removes [key]; removing a missing key is not an error. */
    public suspend fun delete(key: String)

    /** Removes every key that starts with [prefix] (a removed account's or profile's keys); none is not an error. */
    public suspend fun deleteAll(prefix: String)

    /**
     * The file this store has had to keep secrets in unencrypted, readable by every program of this OS user (Linux
     * without a Secret Service: [LinuxSecretStore]), which the app should tell the user of; null while they are in the
     * platform's protected storage.
     */
    public val unprotectedFile: Path? get() = null
}
