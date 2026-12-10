package com.edde746.trackers.trakt

import com.edde746.trackers.ExternalIds
import com.edde746.trackers.TrackerException
import com.edde746.trackers.TrackerService
import com.edde746.trackers.catalog.CatalogItem
import com.edde746.trackers.catalog.CatalogItems
import com.edde746.trackers.catalog.CatalogType
import com.edde746.trackers.catalog.TrackerCatalog
import com.edde746.trackers.catalog.TrackerCatalogPage
import com.edde746.trackers.catalog.TrackerCatalogSource
import com.edde746.trackers.catalog.TrackerWatchlist
import com.edde746.trackers.catalog.WatchlistTarget
import com.edde746.trackers.client.TrackerHttp
import com.edde746.trackers.client.anyNotFound
import com.edde746.trackers.client.arr
import com.edde746.trackers.client.flexibleLong
import com.edde746.trackers.client.obj
import com.edde746.trackers.client.objects
import com.edde746.trackers.client.string
import com.edde746.trackers.client.toJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Trakt's rows: the watchlist, personal
 * recommendations and trending (movies and shows apart), then the user's own lists. The watchlist is also writable.
 */
internal class TraktCatalog(private val api: TraktApi) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.TRAKT

    /** docs.trakt.tv/reference/getuserslistspersonal for the lists. */
    override suspend fun catalogs(): List<TrackerCatalog> = listOf(
        TrackerCatalog(service, WATCHLIST, TrackerCatalog.Kind.WATCHLIST, type = null),
        TrackerCatalog(service, "recommended.movie", TrackerCatalog.Kind.RECOMMENDED, CatalogType.MOVIE),
        TrackerCatalog(service, "recommended.series", TrackerCatalog.Kind.RECOMMENDED, CatalogType.SERIES),
        TrackerCatalog(service, "trending.movie", TrackerCatalog.Kind.TRENDING, CatalogType.MOVIE),
        TrackerCatalog(service, "trending.series", TrackerCatalog.Kind.TRENDING, CatalogType.SERIES),
    ) + api.get("/users/me/lists").jsonArray().objects.mapNotNull { list ->
        val id = list["ids"].obj?.get("trakt").flexibleLong ?: return@mapNotNull null
        TrackerCatalog(service, "$LIST_PREFIX$id", TrackerCatalog.Kind.LIST, type = null, name = list["name"].string)
    }

    /**
     * docs.trakt.tv/reference/postsyncwatchlist and its `/remove`. Trakt answers an add with 201 whatever it resolved,
     * listing under `not_found` what it couldn't: then the title isn't on the list.
     */
    override suspend fun addToWatchlist(target: WatchlistTarget) {
        val answer = api.post("/sync/watchlist", watchlistBody(target)) { it == 200 || it == 201 }.fields()
        if (anyNotFound(answer)) throw TrackerException.Unsupported(service, "watchlist add of a title Trakt doesn't know")
    }

    override suspend fun removeFromWatchlist(target: WatchlistTarget) {
        api.post("/sync/watchlist/remove", watchlistBody(target))
    }

    private fun watchlistBody(target: WatchlistTarget): JsonObject {
        if (target.ids.isEmpty) throw TrackerException.Unsupported(service, "watchlist item without external ids")
        return buildJsonObject {
            put(if (target.isMovie) "movies" else "shows", buildJsonArray { add(buildJsonObject { put("ids", target.ids.toJson()) }) })
        }
    }

    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val path = pathOf(catalog.type)
        val type = catalog.type ?: CatalogType.SERIES
        return when (catalog.kind) {
            // docs.trakt.tv/reference/getsyncwatchlist: `{rank, type, movie|show}` entries in the user's order.
            TrackerCatalog.Kind.WATCHLIST ->
                paged(api.get("/sync/watchlist?$EXTENDED&page=$page&limit=$WATCHLIST_LIMIT"), page) { watchlistEntry(it) }
            // Personal, limit-only (no pages); leaves out what is already on the watchlist.
            TrackerCatalog.Kind.RECOMMENDED -> {
                val response = api.get("/recommendations/$path?$EXTENDED&limit=$ROW_LIMIT&ignore_collected=false&ignore_watchlisted=true")
                TrackerCatalogPage(response.jsonArray().objects.mapNotNull { preview(it, type) }, next = null)
            }
            // `{watchers, movie|show}` entries.
            TrackerCatalog.Kind.TRENDING -> paged(api.get("/$path/trending?$EXTENDED&page=$page&limit=$ROW_LIMIT"), page) { entry ->
                preview(entry[if (type == CatalogType.MOVIE) "movie" else "show"].obj, type)
            }
            // docs.trakt.tv/reference/getuserslistslistitems: `{rank, type, movie|show}` like the watchlist. The id is
            // the list's number [catalogs] gave it; a row from a collection file names anything.
            TrackerCatalog.Kind.LIST -> {
                val id = catalog.id.removePrefix(LIST_PREFIX).toLongOrNull()?.takeIf { it > 0 } ?: throw TrackerException.Unsupported(service, "list id")
                paged(api.get("/users/me/lists/$id/items/movie,show?$EXTENDED&page=$page&limit=$WATCHLIST_LIMIT"), page) { watchlistEntry(it) }
            }
            else -> throw TrackerException.Unsupported(service, "${catalog.kind} row")
        }
    }

    internal companion object {
        private const val WATCHLIST = "watchlist"
        private const val LIST_PREFIX = "list."
        const val EXTENDED = "extended=full,images"
        private const val ROW_LIMIT = 25
        const val WATCHLIST_LIMIT = 100

        /** A page of entries in Trakt's paging (`X-Pagination-Page-Count`): the next page's number while there is one. */
        inline fun paged(response: TrackerHttp.Response, page: Int, item: (JsonObject) -> CatalogItem?): TrackerCatalogPage {
            val pageCount = response.headers["X-Pagination-Page-Count"]?.toIntOrNull()
            return TrackerCatalogPage(
                response.jsonArray().objects.mapNotNull(item),
                next = if (pageCount != null && page < pageCount) (page + 1).toString() else null,
            )
        }

        /** A watchlist or list entry; seasons, episodes and people on it aren't rows. */
        fun watchlistEntry(entry: JsonObject): CatalogItem? = when (entry["type"].string) {
            "movie" -> preview(entry["movie"].obj, CatalogType.MOVIE)
            "show" -> preview(entry["show"].obj, CatalogType.SERIES)
            else -> null
        }

        fun pathOf(type: CatalogType?): String = if (type == CatalogType.MOVIE) "movies" else "shows"

        /**
         * A Trakt movie or show object with `extended=full,images` as an item; image URLs come protocol-less. A show
         * Trakt knows only by its TVDB id is kept with that id.
         */
        fun preview(media: JsonObject?, type: CatalogType): CatalogItem? {
            if (media == null) return null
            val ids = media["ids"].obj
            val external = ExternalIds(
                imdb = CatalogItems.imdb(ids?.get("imdb").string),
                tmdb = CatalogItems.id(ids?.get("tmdb").flexibleLong),
                tvdb = CatalogItems.id(ids?.get("tvdb").flexibleLong),
            )
            if (external.isEmpty) return null
            val images = media["images"].obj
            return CatalogItem(
                type = type,
                name = media["title"].string.orEmpty(),
                ids = external,
                poster = CatalogItems.absoluteUrl(images?.get("poster").arr?.firstOrNull().string),
                background = CatalogItems.absoluteUrl(images?.get("fanart").arr?.firstOrNull().string),
                description = media["overview"].string,
                year = CatalogItems.year(media["year"].flexibleLong),
            )
        }
    }
}
