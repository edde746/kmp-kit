package dev.edde746.trackers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * What one write sent through a [ServiceChannel] did, which sets the wait before the channel's next write.
 */
public class SendResult private constructor(internal val requested: Boolean, internal val wait: Duration) {
    override fun toString(): String = if (!requested) "NOT_SENT" else if (wait == Duration.ZERO) "SENT" else "retryAfter($wait)"

    public companion object {
        /** No request went out (nothing to send, or the write was dropped before it): the next write goes at once. */
        public val NOT_SENT: SendResult = SendResult(requested = false, wait = Duration.ZERO)

        /** A request went out: the next write waits the entry's spacing. */
        public val SENT: SendResult = SendResult(requested = true, wait = Duration.ZERO)

        /**
         * A request went out and the service refused it for its rate limits, naming [wait]
         * ([TrackerException.RateLimited.retryAfterSeconds]): the next write waits that long, and at least the spacing.
         */
        public fun retryAfter(wait: Duration): SendResult = SendResult(requested = true, wait = wait)
    }
}

/**
 * One account's serial write channel with one service. Everything sent to the account (playback reports, watched
 * marks, replays) goes out one request at a time, in order, with a wait after each request: the entry's spacing (the
 * tracker's [Tracker.writeSpacing]), or longer when the service asked for one ([SendResult.retryAfter]). A service may
 * take one write per user at a time (Simkl locks for 20 s and fails what queued behind; Trakt takes one write a
 * second), and trackers don't pace themselves: the channel is what keeps their limits. Services don't wait on each
 * other: each gets its own channel.
 *
 * A burst of playback reports behind one hung request is bounded: past [MAX_QUEUED_REPORTS] waiting reports, the
 * oldest non-terminal one (start, pause, seek) is shed. Stops are never shed, since each carries its item's watch and
 * resume point, and neither are watched marks.
 *
 * Safe to use from any thread, on any dispatcher. [scope] runs the sends; cancelling it stops the channel: what waits
 * then completes `false`, and so does whatever is submitted afterwards, without being sent.
 */
public class ServiceChannel internal constructor(
    private val scope: CoroutineScope,
    private val service: TrackerService,
    logger: TrackerLogger,
    private val clock: Clock,
) {
    public constructor(scope: CoroutineScope, service: TrackerService, logger: TrackerLogger = TrackerLogger.NONE) :
        this(scope, service, logger, Clock.System)

    /** [report] is the playback report an entry carries, `null` for a watched write or replay. */
    private class Entry(val report: ScrobbleState?, val spacing: Duration, val send: suspend () -> SendResult) {
        val done = CompletableDeferred<Boolean>()
    }

    /**
     * The channel at one moment, replaced whole on every change. [running] is the entry being sent or spaced after;
     * [drain] completes when the coroutine sending the queue has ended.
     */
    private class State(val queue: List<Entry>, val running: Entry?, val drain: CompletableJob?)

    private val state = MutableStateFlow(State(emptyList(), running = null, drain = null))
    private val log = Log(logger)

    /**
     * Queues [send], which returns what it did and must not throw (one that does counts as [SendResult.SENT], as does
     * one cancelled on its own while the channel runs); a write that went out waits [spacing] (or what [send] answered)
     * before the next. The answer completes with `true` once it ran, `false` when it was shed, cleared or the channel
     * stopped.
     */
    @OptIn(DelicateCoroutinesApi::class)
    public fun submit(report: ScrobbleState?, spacing: Duration, send: suspend () -> SendResult): Deferred<Boolean> {
        val entry = Entry(report, spacing, send)
        var shed: Entry? = null
        var started: CompletableJob? = null
        state.update { current ->
            var queue = current.queue + entry
            shed = null
            if (queue.count { it.report != null } > MAX_QUEUED_REPORTS) {
                shed = queue.firstOrNull { it.report != null && it.report != ScrobbleState.STOP }?.also { queue = queue - it }
            }
            // The drain is published with the entry, before it starts: an unconfined one may run to its end inside launch.
            started = if (current.drain == null) Job() else null
            State(queue, current.running, current.drain ?: started)
        }
        shed?.let { dropped ->
            dropped.done.complete(false)
            log.d { "${service.id}: ${dropped.report} report shed, too many waiting" }
        }
        // Atomic: the drain runs even when [scope] is already cancelled, so it completes what it finds instead of
        // leaving it waiting.
        started?.let { drain -> scope.launch(start = CoroutineStart.ATOMIC) { drainQueue(drain) } }
        return entry.done
    }

    /** Drops what waits (the request on the wire finishes): their answers complete `false`. */
    public fun clear() {
        val dropped = state.getAndUpdate { State(emptyList(), it.running, it.drain) }.queue
        for (entry in dropped) entry.done.complete(false)
    }

    /**
     * Returns once everything submitted so far, and anything submitted meanwhile, has run, the wait after the last
     * included: a write submitted next goes out within the service's limit.
     */
    public suspend fun settle() {
        while (true) {
            val current = state.value
            val pending = current.queue.lastOrNull() ?: current.running
            when {
                pending != null && !pending.done.isCompleted -> pending.done.await()
                current.drain != null -> current.drain.join()
                else -> return
            }
        }
    }

    private suspend fun drainQueue(drain: CompletableJob) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                var next: Entry? = null
                state.update { current ->
                    next = current.queue.firstOrNull()
                    if (next == null) State(emptyList(), running = null, drain = null) else State(current.queue.drop(1), next, drain)
                }
                val entry = next ?: return
                val result = try {
                    entry.send()
                } catch (e: Exception) {
                    // Only the channel's own end stops it: a send may meet a cancellation of its own (a timeout, a
                    // cancelled job it awaited).
                    if (e is CancellationException) currentCoroutineContext().ensureActive()
                    log.e { "${service.id}: write failed unexpectedly (${e::class.simpleName})" }
                    SendResult.SENT
                }
                entry.done.complete(true)
                if (result.requested) waitOut(maxOf(entry.spacing, result.wait))
            }
        } finally {
            // Only a stopped channel (its scope cancelled) ends with this drain still published and entries left.
            val ended = state.getAndUpdate { if (it.drain === drain) State(emptyList(), running = null, drain = null) else it }
            if (ended.drain === drain) {
                ended.running?.done?.complete(false)
                for (entry in ended.queue) entry.done.complete(false)
            }
            drain.complete()
        }
    }

    /**
     * Waits [wait] by the time of day, looked at every [CLOCK_CHECK]: a service may ask for hours, and [delay] stands
     * still while an Android or Linux device sleeps. Never longer than [wait] awake, wherever the clock is set.
     */
    private suspend fun waitOut(wait: Duration) {
        val until = clock.now() + wait
        var left = wait
        while (left.isPositive()) {
            val step = minOf(left, CLOCK_CHECK)
            delay(step)
            left = minOf(left - step, until - clock.now())
        }
    }

    public companion object {
        public const val MAX_QUEUED_REPORTS: Int = 4

        private val CLOCK_CHECK: Duration = 1.minutes
    }
}
