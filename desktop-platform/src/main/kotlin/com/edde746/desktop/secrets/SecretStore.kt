package com.edde746.desktop.secrets

import java.nio.file.Path

/**
 * The OS's protected storage for an app's small secrets (sign-in tokens): Windows Credential Manager
 * ([WindowsCredentialStore]) or the freedesktop Secret Service ([LibsecretStore], [LinuxSecretStore]). Entries are
 * scoped to the app by the names it gives the store, and to this OS user.
 *
 * Keys are short ASCII names chosen by the app; values are opaque bytes. Calls may block on platform services, so they
 * suspend, off the caller's thread; a store is safe to call from any thread.
 */
interface SecretStore {
    /** The value stored under [key], or null if there is none. */
    suspend fun get(key: String): ByteArray?

    /** Stores [value] under [key], replacing any previous value. */
    suspend fun put(key: String, value: ByteArray)

    /** Removes [key]; removing a missing key is not an error. */
    suspend fun delete(key: String)

    /**
     * The file this store has had to keep secrets in unencrypted, readable by every program of this OS user (Linux
     * without a Secret Service: [LinuxSecretStore]), which the app should tell the user of; null while they are in the
     * platform's protected storage.
     */
    val unprotectedFile: Path? get() = null
}
