package dev.edde746.desktop.secrets

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** GLib's codes as gioenums.h and gspawn.h number them. */
class LibsecretFailureTest {
    private fun unavailable(domain: String, code: Int) = libsecretFailure("lookup", domain, code, "message") is SecretServiceUnavailableException

    private fun assertFails(domain: String, code: Int) {
        val failure = libsecretFailure("lookup", domain, code, "message")
        assertIs<IllegalStateException>(failure)
        assertFalse(failure is SecretServiceUnavailableException, "$domain $code")
    }

    @Test
    fun noDbusLaunchToStartASessionBusMeansNoSecretService() {
        assertTrue(unavailable("g-exec-error-quark", 8)) // G_SPAWN_ERROR_NOENT
    }

    @Test
    fun anyOtherFailureToRunDbusLaunchFailsTheCall() {
        for (code in listOf(0, 1, 3, 4)) assertFails("g-exec-error-quark", code) // FORK, READ, ACCES, PERM
    }

    @Test
    fun noProviderOrNoSessionBusMeansNoSecretService() {
        assertTrue(unavailable("g-dbus-error-quark", 2)) // SERVICE_UNKNOWN
        assertTrue(unavailable("g-dbus-error-quark", 3)) // NAME_HAS_NO_OWNER
        assertTrue(unavailable("g-io-error-quark", 1)) // NOT_FOUND: no bus socket
    }

    @Test
    fun aRefusalFailsTheCall() {
        assertFails("g-dbus-error-quark", 9) // ACCESS_DENIED
        assertFails("g-dbus-error-quark", 10) // AUTH_FAILED
        assertFails("g-io-error-quark", 14) // PERMISSION_DENIED
        assertFails("secret-error", 2) // SECRET_ERROR_IS_LOCKED
    }
}
