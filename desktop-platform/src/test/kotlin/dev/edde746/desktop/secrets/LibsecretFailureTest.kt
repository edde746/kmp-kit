package dev.edde746.desktop.secrets

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** GLib's codes as gioenums.h, gspawn.h and gfileutils.h number them, libsecret's as secret-types.h does. */
class LibsecretFailureTest {
    private fun assertUnavailable(domain: String, vararg codes: Int, operation: String = "lookup") {
        for (code in codes) assertTrue(libsecretFailure(operation, GLibError(domain, code, "")) is SecretServiceUnavailableException, "$operation: $domain $code")
    }

    private fun assertFails(domain: String, vararg codes: Int, operation: String = "lookup") {
        for (code in codes) {
            val failure = assertIs<IllegalStateException>(libsecretFailure(operation, GLibError(domain, code, "")))
            assertFalse(failure is SecretServiceUnavailableException, "$operation: $domain $code")
        }
    }

    @Test
    fun noProviderOfTheServiceMeansNoSecretService() {
        assertUnavailable("g-dbus-error-quark", 2, 3) // SERVICE_UNKNOWN, NAME_HAS_NO_OWNER
        assertUnavailable("g-dbus-error-quark", 23, 25, 26, 27, 31) // SPAWN_EXEC_FAILED, _CHILD_EXITED, _CHILD_SIGNALED, _FAILED, _SERVICE_NOT_FOUND
    }

    @Test
    fun noSessionBusMeansNoSecretService() {
        assertUnavailable("g-io-error-quark", 0, 1, 39) // FAILED (no address), NOT_FOUND (no socket), CONNECTION_REFUSED
        assertUnavailable("g-exec-error-quark", 8) // NOENT: no dbus-launch
        assertUnavailable("g-spawn-exit-error-quark", 1) // dbus-launch failed
        assertUnavailable("g-file-error-quark", 4) // NOENT: no machine id
    }

    /** Inside a Flatpak the portal's refusal (a dismissed unlock prompt) comes as FAILED too: what is stored isn't missing. */
    @Test
    fun aPortalThatKeepsTheKeyOfStoredSecretsFailsTheCall() {
        val refused = GLibError("g-io-error-quark", 0, "user interaction failed")
        for (operation in listOf("lookup", "store")) {
            assertFalse(libsecretFailure(operation, refused, sandboxFile = true) is SecretServiceUnavailableException, operation)
            assertTrue(libsecretFailure(operation, refused, sandboxFile = false) is SecretServiceUnavailableException, "$operation: nothing was stored")
        }
        assertTrue(libsecretFailure("lookup", GLibError("g-io-error-quark", 1, ""), sandboxFile = true) is SecretServiceUnavailableException, "no bus")
    }

    @Test
    fun aServiceThatDoesntAnswerFailsTheCall() {
        assertFails("g-dbus-error-quark", 4, 12, 15, 20) // NO_REPLY, TIMEOUT, DISCONNECTED, TIMED_OUT
        assertFails("g-io-error-quark", 18, 24, 44, 45) // CLOSED, TIMED_OUT, BROKEN_PIPE, NOT_CONNECTED
    }

    @Test
    fun aRefusalOrASystemShortOfResourcesFailsTheCall() {
        assertFails("g-dbus-error-quark", 1, 8, 9, 10, 24, 34) // NO_MEMORY, LIMITS_EXCEEDED, ACCESS_DENIED, AUTH_FAILED, SPAWN_FORK_FAILED, SPAWN_NO_MEMORY
        assertFails("g-io-error-quark", 14, 31) // PERMISSION_DENIED, TOO_MANY_OPEN_FILES
        assertFails("g-exec-error-quark", 0, 1, 3, 4) // FORK, READ, ACCES, PERM
        assertFails("secret-error", 2, operation = "store") // IS_LOCKED
    }

    @Test
    fun noDefaultCollectionMattersToStoringAlone() {
        assertUnavailable("secret-error", 3, operation = "store") // NO_SUCH_OBJECT
        assertUnavailable("g-dbus-error-quark", 19, 41, operation = "store") // UNKNOWN_METHOD, UNKNOWN_OBJECT
        assertFails("secret-error", 3)
        assertFails("g-dbus-error-quark", 19, 41)
    }

    /** Only a lost session is asked again: a refusal, or a prompt the user declined, stands. */
    @Test
    fun onlyAServiceThatIsGoneIsAskedAgainOverANewSession() {
        assertTrue(sessionGone(GLibError("g-dbus-error-quark", 2, "The name :1.5 was not provided by any .service files")))
        assertTrue(sessionGone(GLibError("g-io-error-quark", 36, "The session does not exist")))
        for (error in listOf(
            GLibError("g-dbus-error-quark", 4, "NO_REPLY"),
            GLibError("g-dbus-error-quark", 9, "ACCESS_DENIED"),
            GLibError("g-dbus-error-quark", 10, "AUTH_FAILED"),
            GLibError("g-io-error-quark", 36, "The user declined"),
            GLibError("secret-error", 2, "Cannot create an item in a locked collection"),
        )) assertFalse(sessionGone(error), error.message)
    }
}
