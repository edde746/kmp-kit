package dev.edde746.trackers.catalog

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import kotlinx.serialization.Serializable

/** A whole movie or show to put on or take off a tracker list, by the ids the app found for it; stored with a queued write. */
@Serializable
public data class WatchlistTarget(
    public val isMovie: Boolean,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
)

/**
 * The list a [TrackerCatalogSource] reads that the app can also change: Trakt's and MDBList's watchlist, Simkl's
 * plan-to-watch, MyAnimeList's plan-to-watch and AniList's planning list. Calls throw
 * [dev.edde746.trackers.TrackerException]; `Unsupported` when the service can't name the item.
 *
 * On Simkl, MyAnimeList and AniList the list is a status of the title's one entry, which also holds the user's
 * progress, score and history. Neither call costs the user any of it: an entry they would is left as it is, and the
 * call answers what it was kept for.
 */
public interface TrackerWatchlist {
    /** Puts [target] on the list. An entry in another status that carries progress (watching, completed, …) stays there. */
    public suspend fun addToWatchlist(target: WatchlistTarget): WatchlistOutcome

    /**
     * Takes [target] off the list. Where that deletes the entry, only one that is still planned and carries no
     * progress, score or rewatches goes; one that carries any stays on the list.
     */
    public suspend fun removeFromWatchlist(target: WatchlistTarget): WatchlistOutcome
}

/** What a [TrackerWatchlist] call came to. */
public enum class WatchlistOutcome {
    /** The title is on the list, or off it, as asked: by this call or already before it. */
    DONE,

    /**
     * Nothing changed, for the progress or history the title's entry holds: a title to add isn't on the list, one to
     * remove still is.
     */
    KEPT_PROGRESS,

    /** Nothing changed, for the score the title's entry holds: a title to remove is still on the list. */
    KEPT_SCORE,
}
