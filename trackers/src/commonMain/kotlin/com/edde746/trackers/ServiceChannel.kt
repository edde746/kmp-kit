package com.edde746.trackers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * One account's serial write channel with one service. Everything sent to the account (playback reports, watched
 * marks, replays) goes out one request at a time, in order, with the tracker's [Tracker.writeSpacing] after each
 * request: a service may take one write per user at a time (Simkl locks for 20 s and fails what queued behind; Trakt
 * takes one write a second). Services don't wait on each other: each gets its own channel.
 *
 * A burst of playback reports behind one hung request is bounded: past [MAX_QUEUED_REPORTS] waiting reports, the
 * oldest non-terminal one (start, pause, seek) is shed. Stops are never shed, since each carries its item's watch and
 * resume point, and neither are watched marks. Confined to one thread, as its caller is; [scope] runs the sends and
 * cancelling it stops the channel.
 */
class ServiceChannel(private val scope: CoroutineScope, private val service: TrackerService) {
    /** [report] is the playback report an entry carries, `null` for a watched write or replay. */
    private class Entry(val report: ScrobbleState?, val spacing: Duration, val send: suspend () -> Boolean) {
        val done = CompletableDeferred<Boolean>()
    }

    private val queue = ArrayDeque<Entry>()
    private var drain: Job? = null

    /** The entry being sent, out of [queue]. */
    private var running: Entry? = null

    /**
     * Queues [send], which returns whether a request went out (spacing follows only then) and must not throw. The
     * answer completes with `true` once it ran, `false` when it was shed or the channel stopped.
     */
    fun submit(report: ScrobbleState?, spacing: Duration, send: suspend () -> Boolean): Deferred<Boolean> {
        val entry = Entry(report, spacing, send)
        queue.addLast(entry)
        if (queue.count { it.report != null } > MAX_QUEUED_REPORTS) {
            val shed = queue.firstOrNull { it.report != null && it.report != ScrobbleState.STOP }
            if (shed != null) {
                queue.remove(shed)
                shed.done.complete(false)
                Log.d(TAG) { "${service.id}: ${shed.report} report shed, too many waiting" }
            }
        }
        if (drain == null) drain = scope.launch { drainQueue() }
        return entry.done
    }

    /** Returns once every entry queued, and each one queued meanwhile, ran; the spacing after the last isn't waited. */
    suspend fun settle() {
        while (true) (queue.lastOrNull() ?: running ?: return).done.await()
    }

    private suspend fun drainQueue() {
        try {
            while (true) {
                val entry = queue.removeFirstOrNull() ?: break
                running = entry
                val requested = try {
                    entry.send()
                } catch (e: CancellationException) {
                    entry.done.complete(false)
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, e) { "${service.id}: write failed unexpectedly" }
                    true
                } finally {
                    running = null
                }
                entry.done.complete(true)
                if (requested) delay(entry.spacing)
            }
        } finally {
            drain = null
            // Only a cancelled channel (its scope cancelled) leaves entries behind.
            while (queue.isNotEmpty()) queue.removeFirst().done.complete(false)
        }
    }

    companion object {
        private const val TAG = "trackers"

        const val MAX_QUEUED_REPORTS = 4
    }
}
