package dev.edde746.trackers.client

import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Until when requests are kept back after [service] refused one for its limits, by what the refusal covers (a scope's
 * name: every request, an account, a registration). A hold only extends. Safe from any thread.
 *
 * A hold ends at a time of day: a daily quota's lasts for hours, and the monotonic clocks of Android and Linux stand
 * still while the device sleeps. A [clock] set back to before a hold began ends it.
 */
internal class Holds(private val service: TrackerService, private val clock: Clock) {
    private class Hold(val since: Instant, val until: Instant) {
        fun left(now: Instant): Duration = if (now < since) Duration.ZERO else (until - now).coerceAtLeast(Duration.ZERO)
    }

    private val held = MutableStateFlow<Map<String, Hold>>(emptyMap())

    fun extend(scope: String, by: Duration) {
        val now = clock.now()
        held.update { holds ->
            val current = holds.filterValues { it.left(now).isPositive() }
            current + (scope to Hold(now, maxOf(current[scope]?.until ?: now, now + by)))
        }
    }

    fun holds(scope: String): Boolean = held.value[scope]?.left(clock.now())?.isPositive() == true

    /** @throws TrackerException.RateLimited while any of [scopes] is held, with the longest wait left. */
    fun check(scopes: List<String>) {
        val holds = held.value
        val now = clock.now()
        val left = scopes.maxOf { holds[it]?.left(now) ?: Duration.ZERO }
        if (left.isPositive()) throw TrackerException.RateLimited(service, ceilSeconds(left))
    }

    companion object {
        fun ceilSeconds(duration: Duration): Long = (duration + 999.milliseconds).inWholeSeconds
    }
}
