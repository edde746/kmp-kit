package dev.edde746.desktop.secrets

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs

class LibsecretFailureTest {
    @Test
    fun noDbusLaunchToStartASessionBusMeansNoSecretService() {
        val failure = libsecretFailure("lookup", "g-exec-error-quark", "Failed to execute child process “dbus-launch” (No such file or directory)")
        assertIs<SecretServiceUnavailableException>(failure)
    }

    @Test
    fun aFailureOfTheServiceItselfFailsTheCall() {
        val failure = libsecretFailure("lookup", "secret-error", "the item is not unlocked")
        assertIs<IllegalStateException>(failure)
        assertFalse(failure is SecretServiceUnavailableException)
    }
}
