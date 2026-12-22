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
 * call succeeds.
 */
public interface TrackerWatchlist {
    /** Puts [target] on the list. An entry in another status that carries progress (watching, completed, …) stays there. */
    public suspend fun addToWatchlist(target: WatchlistTarget)

    /**
     * Takes [target] off the list. Where that deletes the entry, only one that is still planned and carries no
     * progress, score or rewatches goes; one that carries any stays on the list.
     */
    public suspend fun removeFromWatchlist(target: WatchlistTarget)
}
