package dev.edde746.trackers.client

import dev.edde746.trackers.Log
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.SeriesProgress
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import kotlin.time.Instant

/** An anime list entry as the next progress write needs it. */
internal data class AnimeListSnapshot(
    /** The entry's episode total, `null` when unknown (still airing). */
    val episodeCount: Int?,
    /** The user has the title on their list. */
    val listed: Boolean,
    /** A rewatch is in progress (MyAnimeList `is_rewatching`, AniList `REPEATING`). */
    val rewatching: Boolean,
    val completed: Boolean,
    /** Finished rewatches so far. */
    val rewatchCount: Int,
    /** Episodes watched on the entry. */
    val progress: Int,
    /** When the entry last changed, `null` when the service doesn't say. */
    val updatedAt: Instant?,
) {
    /** Watched to its end, with no rewatch in progress. */
    val finished: Boolean get() = completed && !rewatching

    /** The entry changed after [time]; `false` when either time isn't known. */
    fun changedSince(time: Instant?): Boolean = time != null && updatedAt != null && updatedAt > time
}

/** What a progress write makes of an entry. */
internal enum class AnimeListStatus { PLANNED, WATCHING, REWATCHING, COMPLETED }

/**
 * The write side MyAnimeList and AniList share: one progress counter per
 * list entry, written as an absolute value once playback crosses the watched threshold.
 *
 * Progress only moves forward: an earlier episode replayed or marked leaves an entry that is further along as it is,
 * a rewatch in progress included. A completed entry is the exception: new progress on it starts a rewatch, as both
 * services model one (MyAnimeList: `completed` with `is_rewatching`; AniList: `REPEATING`), unless the watch is a late
 * one from before the entry's last change: another device finished the title since. Rewatch state is kept,
 * never stomped back to watching: an entry the user set to rewatching stays a rewatch until it completes. Completing
 * a rewatch writes the bumped count as an absolute value from the snapshot, so a replayed completion writes the same
 * count instead of adding another.
 *
 * Every write reads the entry first, never a copy kept from an earlier one: another device or the service's own site
 * may have moved it since. A read that fails fails the write, so the caller can keep it and wait out a rate limit:
 * written blind, a watched write would turn the rewatch of a completed entry into watching, and an unwatch would be
 * lost. Only an entry the service doesn't know reads as none ([loadSnapshot]'s `null`).
 */
internal abstract class AnimeListTracker : SeriesProgress, Rating {
    override val needsAnimeIds: Boolean get() = true

    /** Where the tracker logs. */
    protected abstract val log: Log

    /** The service's id for the entry, from the anime ids. */
    protected abstract fun animeId(anime: AnimeIds?): Int?

    /** The entry, `null` when the service doesn't know [animeId]; any other failure throws. */
    protected abstract suspend fun loadSnapshot(animeId: Int): AnimeListSnapshot?

    /**
     * Writes [progress] and [status] to the entry, its score and dates left alone. [rewatchCount]: the absolute
     * finished-rewatch count, set only when this write completes a rewatch.
     */
    protected abstract suspend fun saveProgress(animeId: Int, progress: Int, status: AnimeListStatus, rewatchCount: Int? = null)

    /**
     * Sets the entry's score on the app's 1–10 scale; 0 clears it. [plan]: the title has no entry yet, and gets a
     * planned one with the score.
     */
    protected abstract suspend fun saveScore(animeId: Int, score: Int, plan: Boolean)

    /** The entry's score on the app's 1–10 scale, `null` for none. */
    protected abstract suspend fun loadScore(animeId: Int): Int?

    override fun seriesEntryId(context: TrackerContext): String? = animeId(context.anime)?.toString()

    /** A movie entry is one unit; an episode claims the entry's progress, else its episode number on the entry. */
    override fun seriesProgress(context: TrackerContext): Int? =
        if (context.isMovie) 1 else context.animeProgress ?: context.animeEpisode

    /**
     * An entry keeps a counter, not dated plays: [watchedAt] only tells a late write whether a finished entry was
     * finished after it. Every claim here is in the entry's numbering, so the entry's total always caps it.
     */
    override suspend fun markWatched(context: TrackerContext, watchedAt: Instant?) {
        val id = animeId(context.anime) ?: return
        val progress = seriesProgress(context)?.takeIf { it > 0 } ?: return
        val snapshot = loadSnapshot(id)
        val total = if (context.isMovie) null else snapshot?.episodeCount
        val watched = if (total != null && progress > total) total else progress
        if (snapshot != null) {
            val covered = if (snapshot.finished) snapshot.changedSince(watchedAt) else watched < snapshot.progress
            if (covered) {
                log.d { "${service.id}: list entry $id stays at ${snapshot.progress}, ahead of $watched" }
                return
            }
        }
        val completed = context.isMovie || (total != null && progress >= total)
        val status = when {
            completed -> AnimeListStatus.COMPLETED
            snapshot != null && (snapshot.rewatching || snapshot.completed) -> AnimeListStatus.REWATCHING
            else -> AnimeListStatus.WATCHING
        }
        saveProgress(id, watched, status, if (completed && snapshot?.rewatching == true) snapshot.rewatchCount + 1 else null)
    }

    /**
     * Unwatching is a progress write, never a removal: the entry's dates, score and rewatch history can't be
     * restored. The entry goes back to just before the first episode unmarked ([TrackerContext.animeEpisode]; a movie
     * entry to zero), keeping the progress before it and its rewatch flag: an entry spanning several seasons keeps the
     * seasons before the one unmarked. An entry not that far along stays as it is, and so does a completed one (new
     * progress on it becomes a rewatch), but for a movie never rewatched: its one mark made it completed, so without
     * the mark it is planned, unless the entry changed after a late unmark's [unwatchedAt]: another device finished the
     * movie since. Without that episode, or with no entry on the service, nothing is written: a blind write is the one
     * that could destroy state.
     */
    override suspend fun markUnwatched(context: TrackerContext, unwatchedAt: Instant?) {
        val id = animeId(context.anime) ?: return
        val from = if (context.isMovie) 1 else context.animeEpisode?.takeIf { it > 0 } ?: return
        val snapshot = loadSnapshot(id) ?: return
        if (snapshot.finished) {
            if (context.isMovie && snapshot.rewatchCount == 0 && !snapshot.changedSince(unwatchedAt)) {
                saveProgress(id, 0, AnimeListStatus.PLANNED)
            }
            return
        }
        if (snapshot.progress < from) return
        saveProgress(id, from - 1, if (snapshot.rewatching) AnimeListStatus.REWATCHING else AnimeListStatus.WATCHING)
    }

    override suspend fun rating(target: RatingTarget): Int? = loadScore(ratingId(target))

    /**
     * The services create the entry a score has none of, AniList as being watched since today: a title rated without
     * one is planned, which claims nothing.
     */
    override suspend fun rate(target: RatingTarget, score: Int) {
        val id = ratingId(target)
        val snapshot = loadSnapshot(id) ?: throw TrackerException.Unsupported(service, "rating of a title the service doesn't know")
        saveScore(id, score.coerceIn(1, 10), plan = !snapshot.listed)
    }

    /** Clearing would create the missing entry too: without one there is no rating to clear. */
    override suspend fun clearRating(target: RatingTarget) {
        val id = ratingId(target)
        if (loadSnapshot(id)?.listed == true) saveScore(id, 0, plan = false)
    }

    /** A list entry is a whole movie, show or season; an episode has no score of its own. */
    private fun ratingId(target: RatingTarget): Int {
        if (target.kind == RatingKind.EPISODE) throw TrackerException.Unsupported(service, "episode rating")
        return animeId(target.anime) ?: throw TrackerException.Unsupported(service, "rating without an anime id")
    }
}
