package dev.edde746.trackers.catalog

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerService

/** Whether a title is a film or a show (series, anime series). */
public enum class CatalogType { MOVIE, SERIES }

/**
 * One list of a connected tracker account.
 *
 * @param id stable within the account and service (`watchlist`, `trending.movie`, `list.1234`; a public list's own id:
 *   `1234`, `user/slug`).
 * @param type the type of the list's items, or `null` when the list mixes both (watchlists, MDBList lists).
 * @param name the list's own name for [Kind.LIST] and [Kind.PUBLIC_LIST]; the other kinds are titled by the app.
 */
public data class TrackerCatalog(
    public val service: TrackerService,
    public val id: String,
    public val kind: Kind,
    public val type: CatalogType?,
    public val name: String? = null,
) {
    /** What a list is. The names are stable, to store. */
    public enum class Kind {
        /** Trakt's and MDBList's watchlist. */
        WATCHLIST,

        /** Trakt's personal recommendations. */
        RECOMMENDED,

        /** Trakt's trending movies or shows. */
        TRENDING,

        /** Simkl's plan-to-watch. */
        PLAN_TO_WATCH,

        /** MyAnimeList's plan-to-watch and AniList's planning list. */
        PLANNING,

        /** Anime airing now, by MyAnimeList's ranking or AniList's popularity. */
        AIRING,

        /** A list the user made (Trakt's and MDBList's own lists). */
        LIST,

        /**
         * A public list by its URL, readable by anyone: Trakt's numeric list id
         * ([dev.edde746.trackers.trakt.TraktLists]), MDBList's numeric id or its page's path (`user/slug`,
         * `official/movies/slug`, `user/external/<number>`).
         */
        PUBLIC_LIST;

        public companion object {
            /** `null` for a name this version doesn't know. */
            public fun fromName(name: String): Kind? = entries.firstOrNull { it.name == name }
        }
    }
}

/**
 * A title on a tracker list, by the ids the service gave it: at least one of [ids] and [anime] (items with neither
 * are left out of a page). An IMDb id is kept only when it is one (`tt` and digits); TMDB and TVDB ids as the
 * service numbers them, so a show Trakt knows only by its TVDB id comes with that id alone.
 *
 * @param anime the anime-list ids; on Simkl's lists every title's, anime or not, for its [AnimeIds.simkl].
 * @param poster an absolute URL; [background] as well.
 */
public data class CatalogItem(
    public val type: CatalogType,
    public val name: String,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val poster: String? = null,
    public val background: String? = null,
    public val description: String? = null,
    public val year: Int? = null,
)

/**
 * One page of a [TrackerCatalog], in the service's order.
 *
 * @param next the cursor of the next page, `null` on the last one.
 */
public class TrackerCatalogPage(public val items: List<CatalogItem>, public val next: String?)

/** The read side of one connected tracker account. Calls throw [dev.edde746.trackers.TrackerException]. */
public interface TrackerCatalogSource {
    public val service: TrackerService

    /** The rows this account offers, in display order (MDBList's lists are the account's own). */
    public suspend fun catalogs(): List<TrackerCatalog>

    /** The page of [catalog] at [cursor] (`null`: the first). */
    public suspend fun page(catalog: TrackerCatalog, cursor: String? = null): TrackerCatalogPage

    /**
     * The public list [input] names (its page's link, or its id) as a [TrackerCatalog.Kind.PUBLIC_LIST] with its name;
     * null when [input] names no list of this service's, and for a service without public lists by link (Simkl, MAL,
     * AniList).
     *
     * @throws dev.edde746.trackers.TrackerException when the service can't be asked or has no such list.
     */
    public suspend fun publicList(input: String): TrackerCatalog? = null
}
