package dev.edde746.trackers.catalog

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerCredentials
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
public class TrackerCatalog(
    public val service: TrackerService,
    public val id: String,
    public val kind: Kind,
    public val type: CatalogType?,
    public val name: String? = null,
) {
    /** What a list is. A later version may add kinds: [entries] grows, and a `when` over them needs an `else` branch. */
    public class Kind private constructor(public val name: String) {
        override fun toString(): String = name

        public companion object {
            /** Trakt's and MDBList's watchlist. */
            public val WATCHLIST: Kind = Kind("WATCHLIST")

            /** Trakt's personal recommendations. */
            public val RECOMMENDED: Kind = Kind("RECOMMENDED")

            /** Trakt's trending movies or shows. */
            public val TRENDING: Kind = Kind("TRENDING")

            /** Simkl's plan-to-watch. */
            public val PLAN_TO_WATCH: Kind = Kind("PLAN_TO_WATCH")

            /** MyAnimeList's plan-to-watch and AniList's planning list. */
            public val PLANNING: Kind = Kind("PLANNING")

            /** Anime airing now, by MyAnimeList's ranking or AniList's popularity. */
            public val AIRING: Kind = Kind("AIRING")

            /** A list the user made (Trakt's and MDBList's own lists). */
            public val LIST: Kind = Kind("LIST")

            /**
             * A public list by its URL, readable by anyone: Trakt's numeric list id
             * ([dev.edde746.trackers.trakt.TraktLists]), MDBList's `user/slug` or numeric id.
             */
            public val PUBLIC_LIST: Kind = Kind("PUBLIC_LIST")

            /** Every kind this version knows; [name] is stable, to store. */
            public val entries: List<Kind> = listOf(WATCHLIST, RECOMMENDED, TRENDING, PLAN_TO_WATCH, PLANNING, AIRING, LIST, PUBLIC_LIST)

            /** `null` for a name this version doesn't know. */
            public fun fromName(name: String): Kind? = entries.firstOrNull { it.name == name }
        }
    }

    override fun equals(other: Any?): Boolean = other is TrackerCatalog && service == other.service && id == other.id &&
        kind == other.kind && type == other.type && name == other.name

    override fun hashCode(): Int = (service.hashCode() * 31 + id.hashCode()) * 31 + kind.hashCode()

    override fun toString(): String = "TrackerCatalog(service=$service, id=$id, kind=$kind, type=$type, name=$name)"

    public fun copy(
        service: TrackerService = this.service,
        id: String = this.id,
        kind: Kind = this.kind,
        type: CatalogType? = this.type,
        name: String? = this.name,
    ): TrackerCatalog = TrackerCatalog(service, id, kind, type, name)
}

/**
 * A title on a tracker list, by the ids the service gave it: at least one of [ids] and [anime] (items with neither
 * are left out of a page). An IMDb id is kept only when it is one (`tt` and digits); TMDB and TVDB ids as the
 * service numbers them, so a show Trakt knows only by its TVDB id comes with that id alone.
 *
 * @param poster an absolute URL; [background] as well.
 */
public class CatalogItem(
    public val type: CatalogType,
    public val name: String,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val poster: String? = null,
    public val background: String? = null,
    public val description: String? = null,
    public val year: Int? = null,
) {
    override fun equals(other: Any?): Boolean = other is CatalogItem && type == other.type && name == other.name &&
        ids == other.ids && anime == other.anime && poster == other.poster && background == other.background &&
        description == other.description && year == other.year

    override fun hashCode(): Int = ((type.hashCode() * 31 + name.hashCode()) * 31 + ids.hashCode()) * 31 + anime.hashCode()

    override fun toString(): String = "CatalogItem(type=$type, name=$name, ids=$ids, anime=$anime, year=$year)"

    public fun copy(
        type: CatalogType = this.type,
        name: String = this.name,
        ids: ExternalIds = this.ids,
        anime: AnimeIds? = this.anime,
        poster: String? = this.poster,
        background: String? = this.background,
        description: String? = this.description,
        year: Int? = this.year,
    ): CatalogItem = CatalogItem(type, name, ids, anime, poster, background, description, year)
}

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

/**
 * A [dev.edde746.trackers.TrackerProvider] whose service also has a read side. The five services' sources
 * also implement [TrackerWatchlist] for the list they read.
 */
public interface TrackerCatalogProvider {
    /**
     * The read side of the account behind [credentials]; a new instance per connection.
     *
     * @throws IllegalArgumentException when [credentials] are another service's account.
     */
    public fun catalog(credentials: TrackerCredentials): TrackerCatalogSource
}
