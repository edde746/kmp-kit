package dev.edde746.trackers.client

import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Until when requests are kept back after [service] refused one for its limits, by what the refusal covers (a scope's
 * name: every request, an account, a registration). A hold only extends. Safe from any thread.
 */
internal class Holds(private val service: TrackerService, private val timeSource: TimeSource.WithComparableMarks) {
    private val until = MutableStateFlow<Map<String, ComparableTimeMark>>(emptyMap())

    fun extend(scope: String, by: Duration) {
        val end = timeSource.markNow() + by
        until.update { held -> held.filterValues { it.hasNotPassedNow() } + (scope to maxOf(held[scope] ?: end, end)) }
    }

    fun holds(scope: String): Boolean = until.value[scope]?.hasNotPassedNow() == true

    /** @throws TrackerException.RateLimited while any of [scopes] is held, with the longest wait left. */
    fun check(scopes: List<String>) {
        val held = until.value
        val left = scopes.mapNotNull { held[it] }.maxOrNull()?.let { -it.elapsedNow() } ?: return
        if (left.isPositive()) throw TrackerException.RateLimited(service, ceilSeconds(left))
    }

    companion object {
        fun ceilSeconds(duration: Duration): Long = (duration + 999.milliseconds).inWholeSeconds
    }
}
