package dev.edde746.trackers.catalog

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import kotlinx.serialization.Serializable

/** A whole movie or show to put on or take off a tracker list, by the ids the app found for it; stored with a queued write. */
@Serializable
public class WatchlistTarget(
    public val isMovie: Boolean,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
) {
    override fun equals(other: Any?): Boolean = other is WatchlistTarget && isMovie == other.isMovie && ids == other.ids && anime == other.anime

    override fun hashCode(): Int = (isMovie.hashCode() * 31 + ids.hashCode()) * 31 + anime.hashCode()

    override fun toString(): String = "WatchlistTarget(isMovie=$isMovie, ids=$ids, anime=$anime)"
}

/**
 * The list a [TrackerCatalogSource] reads that the app can also change: Trakt's and
 * MDBList's watchlist, Simkl's plan-to-watch, MyAnimeList's plan-to-watch and AniList's planning list. Calls throw
 * [dev.edde746.trackers.TrackerException]; `Unsupported` when the service can't name the item.
 */
public interface TrackerWatchlist {
    public suspend fun addToWatchlist(target: WatchlistTarget)

    /**
     * Takes [target] off the list. Where removing means deleting the whole list entry (Simkl, MyAnimeList, AniList),
     * an entry that has moved on (watching, completed) is already off the list and is left alone, so a removal never
     * costs the user's progress, score or history.
     */
    public suspend fun removeFromWatchlist(target: WatchlistTarget)
}
