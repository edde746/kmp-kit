package com.edde746.trackers

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class DeviceCodePollerTest {
    private fun grant(expiresIn: Long, interval: Long) = DeviceCodeGrant("dc-Q7w9", "WDJB-MJHT", "https://example.com/device", null, expiresIn, interval)

    @Test
    fun aCodeThatExpiresDuringTheWaitIsNeverProbed() = runTest {
        var probes = 0
        val answer = DeviceCodePoller.poll(grant(expiresIn = 5, interval = 30), testScheduler.timeSource) { probes++; DevicePoll.Pending }
        assertEquals(DevicePoll.Expired, answer)
        assertEquals(0, probes)
        assertEquals(5_000L, testScheduler.currentTime, "the wait ends with the code")
    }

    @Test
    fun aProbeStillRunningWhenTheCodeExpiresIsCancelled() = runTest {
        val answer = DeviceCodePoller.poll(grant(expiresIn = 12, interval = 5), testScheduler.timeSource) { awaitCancellation() }
        assertEquals(DevicePoll.Expired, answer)
        assertEquals(12_000L, testScheduler.currentTime)
    }

    @Test
    fun aSlowDownWidensTheIntervalAndARetryAfterIsWaitedOut() = runTest {
        val at = mutableListOf<Long>()
        val answers = ArrayDeque(listOf<DevicePoll>(DevicePoll.SlowDown(), DevicePoll.SlowDown(retryAfter = 60.seconds), DevicePoll.Pending, DevicePoll.Success(JsonObject(emptyMap()))))
        val answer = DeviceCodePoller.poll(grant(expiresIn = 900, interval = 5), testScheduler.timeSource) {
            at += testScheduler.currentTime
            answers.removeFirst()
        }
        assertIs<DevicePoll.Success>(answer)
        // 5 s, then 10 s after a slow-down, then the service's 60 s (past the 15 s interval), then 15 s.
        assertEquals(listOf(5_000L, 15_000L, 75_000L, 90_000L), at)
    }

    @Test
    fun aGrantsTextLeavesTheCodesOut() {
        val text = grant(900, 5).toString()
        assertFalse("WDJB-MJHT" in text || "dc-Q7w9" in text, text)
    }
}
