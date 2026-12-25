package dev.edde746.trackers

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * One connected tracker account's write side. An instance is bound to one
 * account for its whole life: a reconnect or sign-out builds a new one, so the caller can compare instances to tell
 * whether a deferred write still belongs to the account it was built for.
 *
 * The caller decides when to write: playback lifecycle for [RealtimeScrobble] trackers, a watched threshold and
 * manual marks for the rest, which items an account takes; a tracker only talks to its service. Every call may throw
 * a [TrackerException]; anything else is a permanent failure.
 */
public interface Tracker {
    public val service: TrackerService

    /**
     * Whether the tracker can only identify items by anime ids (MyAnimeList, AniList): a write for it needs
     * [TrackerContext.anime].
     */
    public val needsAnimeIds: Boolean

    /**
     * Minimum gap after each write sent to this account, from the service's documented limit (Trakt and Simkl: one
     * POST a second; MDBList: 300 writes in 5 minutes; AniList: 90, for now 30, requests a minute). The tracker doesn't
     * keep it itself: the caller does, by sending every write to the account through one [ServiceChannel]. (Simkl
     * also paces its writes inside, across accounts, since its blocks grow with every overage.)
     */
    public val writeSpacing: Duration get() = DEFAULT_WRITE_SPACING

    /**
     * Records [context] as watched. [watchedAt] is when the watch happened, set when a queued write is replayed late;
     * services that can't take a date record "now", and MyAnimeList and AniList skip it on an entry finished since.
     */
    public suspend fun markWatched(context: TrackerContext, watchedAt: Instant? = null)

    /**
     * Takes back that [context] was watched. [unwatchedAt] is when the user did, set when a queued write is replayed
     * late: MyAnimeList and AniList skip it on a movie finished since, the others remove every watch they have.
     */
    public suspend fun markUnwatched(context: TrackerContext, unwatchedAt: Instant? = null)

    public companion object {
        /** The drain spacing for a service that documents no write limit (MyAnimeList). */
        public val DEFAULT_WRITE_SPACING: Duration = 50.milliseconds
    }
}

/**
 * History is one row per movie and episode (Trakt, Simkl, MDBList), and unwatching a single episode means something.
 * Every write endpoint of these services takes arrays, so a caller hands a season or show over in batches
 * ([writeHistory]) and a service's write limit counts requests, not episodes.
 */
public interface EpisodeHistory : Tracker {
    /**
     * The name of the remote row a history write for [context] changes, or `null` when the tracker can't name one
     * (then no write could apply either). It is built from the ids [context] carries, by a fixed preference (IMDb,
     * TMDB, TVDB, then the service's own), so two contexts with the same ids always get the same name, and a context
     * that gains a more preferred id gets a new one. It names the title; [context]'s season and episode tell its episodes
     * apart. An episode only its own ids ([TrackerContext.episodeIds]) can name goes by one of those. An episode that
     * lacks a season or number and goes by its anime list entry has its number there in the name. A caller that coalesces
     * stored writes on it keeps the name it stored with each write rather than recomputing it from enriched ids.
     */
    public fun historyRowIdentity(context: TrackerContext): String?

    /**
     * Records ([watched]) or removes every one of [items] in one request: [markWatched] and [markUnwatched] for many.
     * One item watched at several times is several plays. Items the service can't address are left out, and nothing is
     * sent when none is left. Returns the items the service answered it doesn't know: the write didn't apply to them,
     * and no retry would, but for an episode named by [TrackerContext.episodeIds]: the service may know it by its
     * numbers, which a context without those ids sends. Only [TrackerContext.tmdbNumbers] are sure to mean the same one.
     */
    public suspend fun writeHistory(items: List<HistoryItem>, watched: Boolean): List<HistoryItem>
}

/** One item of a [EpisodeHistory.writeHistory]; [watchedAt] as [Tracker.markWatched]'s, ignored by a removal. */
public data class HistoryItem(public val context: TrackerContext, public val watchedAt: Instant? = null)

/**
 * One progress counter per series entry instead of per-episode rows (MyAnimeList, AniList). Unwatching
 * ([markUnwatched]) takes the entry back to before the first episode unmarked ([TrackerContext.animeEpisode]; a movie
 * entry to nothing, planned again when it was completed), so it never touches the progress before it; a context without
 * that episode changes nothing, and neither does one of a completed series.
 */
public interface SeriesProgress : Tracker {
    /** The list entry a write for [context] changes, or `null` when the tracker can't map the item. */
    public fun seriesEntryId(context: TrackerContext): String?

    /**
     * The absolute progress a watched write for [context] claims on that entry. Claims are monotonic: two claims for
     * one entry coalesce to the higher, and one a completed write already covers is dropped.
     */
    public fun seriesProgress(context: TrackerContext): Int?
}

/** A playback report. [SEEK] is a checkpoint, not a transition: playback goes on, the position just jumped. */
public enum class ScrobbleState { START, PAUSE, SEEK, STOP }

/**
 * How closely one service tolerates repeated playback reports. Each rule comes from a documented server-side
 * constraint, so it lives with the tracker that knows it.
 *
 * @param resendThrottle minimum gap before the same state (a re-`start`) may be reported again.
 * @param seekThrottle minimum gap between two seek checkpoints, or `null` when the service wants none.
 * @param startPercent the position (0–100) before which a playback isn't to be reported: the service ignores a stop
 *   there, so a start would go on showing a title that was left at once as being watched.
 */
public data class ScrobblePolicy(
    public val resendThrottle: Duration,
    public val seekThrottle: Duration?,
    public val startPercent: Double = 0.0,
)

/**
 * Takes live playback reports (Trakt, Simkl, MDBList) and decides watched state from them. A caller leaves such a
 * tracker out of its own watched-threshold mark for a playback it reported, so one watch never makes two writes.
 * Manual marks and replays of failed writes still go through [markWatched].
 */
public interface RealtimeScrobble : Tracker {
    public val scrobblePolicy: ScrobblePolicy

    /**
     * Reports [state] with the playback position as a percentage of the duration (0–100, never inflated).
     * [watchedPercent] is where the caller's own watched threshold lies, the same in every report of a playback: Simkl
     * and MDBList record a stop from there on (from 50 to 100), Trakt always from 80, as they do without one.
     */
    public suspend fun scrobble(context: TrackerContext, state: ScrobbleState, progressPercent: Double, watchedPercent: Int? = null)

    /**
     * Called after an accepted [ScrobbleState.STOP] when the caller counts the playback as watched, with that stop's
     * [progressPercent] and [watchedPercent]. The service's own completion rule may be stricter; only the tracker knows
     * whether its stop already recorded the watch, so it records it here or does nothing.
     */
    public suspend fun reconcileWatchedAfterStop(context: TrackerContext, progressPercent: Double, watchedPercent: Int? = null)
}

/**
 * Reads and writes the user's rating. Scores are 1–10; services with another scale convert. A target the service can't
 * rate (its kind, its ids, a season or episode without its number) fails as [TrackerException.Unsupported].
 */
public interface Rating : Tracker {
    /**
     * The account's rating of [target], or `null` when there is none. Trakt, Simkl and MDBList answer only the whole
     * list of the account's ratings: the tracker reads it once and keeps it in memory, with the ratings given through
     * it, and shows one given or removed elsewhere up to a quarter of an hour late.
     */
    public suspend fun rating(target: RatingTarget): Int?

    public suspend fun rate(target: RatingTarget, score: Int)

    public suspend fun clearRating(target: RatingTarget)
}
