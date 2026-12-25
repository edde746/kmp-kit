package dev.edde746.trackers.client

import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** A rating a service lists: the title's [ids] (a season's or an episode's show's), its numbers and the 1–10 [score]. */
internal class RatedTitle(val ids: JsonObject, val score: Int, val season: Int? = null, val episode: Int? = null)

/**
 * An account's own ratings, which Trakt, Simkl and MDBList answer only as whole lists: each kind's list is read once
 * and kept in memory, changed by the account's own writes ([wrote]). A list older than [CHECK_AFTER], or from before
 * [mayHaveChanged], is read again only when the service says that the ratings changed since. Safe from any thread.
 *
 * @param changedAt when the service says the ratings of a kind last changed, `null` when it doesn't.
 * @param read every rating of a kind, and of the other kinds a service answers with it.
 */
internal class KeptRatings(
    private val clock: Clock,
    private val changedAt: suspend (RatingKind) -> String?,
    private val read: suspend (RatingKind) -> Map<RatingKind, List<RatedTitle>>,
) {
    /** [doubts] is [State.doubts] as of the check. */
    private class Kept(val titles: List<RatedTitle>, val changedAt: String?, val checkedAt: Instant, val doubts: Int)

    /** A rating the account gave since its list was read; no [score] is a removal. */
    private class Write(val target: RatingTarget, val ids: JsonObject, val score: Int?)

    /** [doubts] counts the calls of [mayHaveChanged]. */
    private class State(val lists: Map<RatingKind, Kept>, val writes: List<Write>, val doubts: Int)

    private val state = MutableStateFlow(State(emptyMap(), emptyList(), doubts = 0))

    /** Readers of a list being read wait for it instead of reading it too. */
    private val reading = Mutex()

    /** The account's score of [target], which goes by [ids]; `null` without one. */
    suspend fun score(target: RatingTarget, ids: JsonObject): Int? {
        reading.withLock { refresh(target.kind) }
        val current = state.value
        val write = current.writes.lastOrNull {
            it.target.kind == target.kind && names(target, it.ids, it.target.season, it.target.episode, ids)
        }
        if (write != null) return write.score
        return current.lists[target.kind]?.titles?.firstOrNull { names(target, it.ids, it.season, it.episode, ids) }?.score
    }

    /** The service took [score] for [target], or its removal (`null`). */
    fun wrote(target: RatingTarget, ids: JsonObject, score: Int?) {
        state.update { State(it.lists, it.writes + Write(target, ids, score), it.doubts) }
    }

    /** Another write of the account may have changed ratings too: the next [score] asks the service whether it did. */
    fun mayHaveChanged() {
        state.update { State(it.lists, it.writes, it.doubts + 1) }
    }

    private suspend fun refresh(kind: RatingKind) {
        val now = clock.now()
        val known = state.value
        val kept = known.lists[kind]
        if (kept != null && kept.doubts == known.doubts && now - kept.checkedAt in Duration.ZERO..<CHECK_AFTER) return
        // Asked before the read: a rating given during it moves the time once more.
        val changed = changedAt(kind)
        if (kept != null && changed != null && changed == kept.changedAt) {
            state.update { State(it.lists + (kind to Kept(kept.titles, changed, now, known.doubts)), it.writes, it.doubts) }
            return
        }
        // A caller who leaves lets the read finish: a long list, many pages, would otherwise start over for the next one.
        withContext(NonCancellable) {
            val before = state.value.writes.toSet()
            val lists = read(kind)
            // A write made while the lists were read may be missing from them, so it stays.
            state.update { current ->
                State(
                    current.lists + lists.mapValues { (_, titles) -> Kept(titles, changed, now, known.doubts) },
                    current.writes.filterNot { it in before && it.target.kind in lists },
                    current.doubts,
                )
            }
        }
    }

    private fun names(target: RatingTarget, ids: JsonObject, season: Int?, episode: Int?, targetIds: JsonObject): Boolean {
        val numbers = when (target.kind) {
            RatingKind.MOVIE, RatingKind.SHOW -> true
            RatingKind.SEASON -> season == target.season
            RatingKind.EPISODE -> season == target.season && episode == target.episode
        }
        return numbers && RatingMatch.idsMatch(ids, targetIds)
    }

    companion object {
        /** How long a rating given elsewhere may go unseen. */
        val CHECK_AFTER: Duration = 15.minutes
    }
}
