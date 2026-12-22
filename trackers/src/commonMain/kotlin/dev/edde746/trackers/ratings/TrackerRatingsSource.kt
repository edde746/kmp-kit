package dev.edde746.trackers.ratings

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerService

/**
 * A whole title as the trackers are asked about its scores.
 *
 * @param movie a film; otherwise a show (series, anime series).
 * @param anime the anime-list ids, for MyAnimeList and AniList (and Simkl, which takes them too).
 * @param trakt Trakt's own id of the title, where the app has it: Trakt is then asked without looking the title up.
 * @param traktSlug Trakt's slug of the title, used the same way when there is no [trakt] id.
 */
public data class RatingTitle(
    public val movie: Boolean,
    public val ids: ExternalIds,
    public val anime: AnimeIds? = null,
    public val trakt: Int? = null,
    public val traktSlug: String? = null,
)

/** The public scores one connected tracker account can read for a title. */
public interface TrackerRatingsSource {
    public val service: TrackerService

    /** The service knows titles by their anime-list ids only (MyAnimeList, AniList): ask after resolving those. */
    public val needsAnimeIds: Boolean get() = false

    /**
     * The scores the service has for [title]: its own, and the other sources' it reports (MDBList: Rotten Tomatoes,
     * IMDb, …; Simkl: IMDb, MyAnimeList). Empty when it doesn't know the title.
     *
     * @throws dev.edde746.trackers.TrackerException when the request failed (rate limited, unreachable, …).
     */
    public suspend fun ratings(title: RatingTitle): List<TitleRating>
}
