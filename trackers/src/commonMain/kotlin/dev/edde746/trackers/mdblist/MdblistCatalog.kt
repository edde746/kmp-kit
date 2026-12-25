package dev.edde746.trackers.mdblist

import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.CatalogItems
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogPage
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.catalog.TrackerWatchlist
import dev.edde746.trackers.catalog.WatchlistOutcome
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.anyNotFound
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * MDBList's rows: the watchlist, which is also writable, and each list the user made (`GET /lists/user`), movies and
 * shows together in the list's order.
 */
internal class MdblistCatalog(private val api: AccountApi) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.MDBLIST

    /**
     * `POST /watchlist/items/add` and `/remove` with the documented `{"movies": [{"ids": …}]}` shape. An add answers
     * how many items MDBList couldn't find (`not_found`): then the title isn't on the list.
     */
    override suspend fun addToWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val answer = api.post("/watchlist/items/add", watchlistBody(target)).fields()
        if (anyNotFound(answer)) throw TrackerException.Unsupported(service, "watchlist add of a title MDBList doesn't know")
        return WatchlistOutcome.DONE
    }

    override suspend fun removeFromWatchlist(target: WatchlistTarget): WatchlistOutcome {
        api.post("/watchlist/items/remove", watchlistBody(target))
        return WatchlistOutcome.DONE
    }

    private fun watchlistBody(target: WatchlistTarget): JsonObject {
        val ids = mdblistIds(target.ids) ?: throw TrackerException.Unsupported(service, "watchlist item without an IMDb or TMDB id")
        return buildJsonObject {
            put(if (target.isMovie) "movies" else "shows", buildJsonArray { add(buildJsonObject { put("ids", ids) }) })
        }
    }

    override suspend fun catalogs(): List<TrackerCatalog> {
        val lists = api.get("/lists/user").jsonArray().objects.mapNotNull { list ->
            val id = list["id"].flexibleLong ?: return@mapNotNull null
            TrackerCatalog(service, "$LIST_PREFIX$id", TrackerCatalog.Kind.LIST, type = null, name = list["name"].string)
        }
        return listOf(TrackerCatalog(service, WATCHLIST, TrackerCatalog.Kind.WATCHLIST, type = null)) + lists
    }

    /**
     * The public list [input] names ([mdblistPublicListId]: a list's page, `user/slug` or a numeric id), looked up with
     * `GET /lists/{listid}` or `GET /lists/{user}/{slug}` (an array of one list) for its name. Null when [input] names
     * no list; [TrackerException.Api] 404 when MDBList has none there.
     */
    override suspend fun publicList(input: String): TrackerCatalog? {
        val id = mdblistPublicListId(input) ?: return null
        val list = api.get("/lists/$id").jsonArray().objects.firstOrNull() ?: throw TrackerException.Api(service, 404)
        return TrackerCatalog(service, id, TrackerCatalog.Kind.PUBLIC_LIST, type = null, name = list["name"].string)
    }

    /**
     * One page of list items (api.mdblist.com/docs/, `GET /lists/{listid}/items`, a public list's also
     * `GET /lists/{user}/{slug}/items`), by offset. A list of one [TrackerCatalog.type] keeps that type's.
     */
    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        val path = when (catalog.kind) {
            TrackerCatalog.Kind.WATCHLIST -> "/watchlist/items"
            // The list's number [catalogs] gave it; a row from a collection file names anything.
            TrackerCatalog.Kind.LIST -> "/lists/${catalog.id.removePrefix(LIST_PREFIX).toLongOrNull()?.takeIf { it > 0 } ?: throw TrackerException.Unsupported(service, "list id")}/items"
            TrackerCatalog.Kind.PUBLIC_LIST -> "/lists/${mdblistPublicListId(catalog.id) ?: throw TrackerException.Unsupported(service, "list id")}/items"
            else -> throw TrackerException.Unsupported(service, "${catalog.kind} row")
        }
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val response = api.get(path, "limit=$PAGE_SIZE&offset=$offset&unified=true&append_to_response=poster,description")
        val body = response.json()
        if (body !is JsonArray && body !is JsonObject) throw response.unreadable("a list's items")
        val rows = rows(body)
        val items = rows.mapNotNull { (entry, type) -> if (type == null || catalog.type != null && catalog.type != type) null else preview(entry, type) }
        val hasMore = (body.obj?.get("pagination").obj?.get("has_more") as? JsonPrimitive)?.booleanOrNull
            ?: response.headers["X-Has-More"]?.toBooleanStrictOrNull()
            ?: (rows.size >= PAGE_SIZE)
        return TrackerCatalogPage(items, next = if (hasMore) (offset + PAGE_SIZE).toString() else null)
    }

    private companion object {
        const val WATCHLIST = "watchlist"
        const val LIST_PREFIX = "list."
        const val PAGE_SIZE = 100

        /**
         * A page's entries with their types, in the list's order: with `unified` one array of both, whose place in the
         * answer MDBList doesn't document; split into `movies` and `shows`, merged back by `rank`.
         */
        fun rows(body: JsonElement): List<Pair<JsonObject, CatalogType?>> {
            if (body is JsonArray) return body.objects.map { it to type(it["mediatype"].string) }
            return body.obj.orEmpty()
                .flatMap { (group, entries) -> entries.objects.map { it to (type(it["mediatype"].string) ?: type(group.removeSuffix("s"))) } }
                .sortedBy { (entry) -> entry["rank"].flexibleLong ?: Long.MAX_VALUE }
        }

        private fun type(name: String?): CatalogType? = when (name) {
            "movie" -> CatalogType.MOVIE
            "show" -> CatalogType.SERIES
            else -> null
        }

        /** A list item; `id` is the TMDB id when `ids` doesn't say. */
        fun preview(entry: JsonObject, type: CatalogType): CatalogItem? {
            val ids = entry["ids"].obj
            val external = ExternalIds(
                imdb = CatalogItems.imdb(ids?.get("imdb").string ?: entry["imdb_id"].string),
                tmdb = CatalogItems.id(ids?.get("tmdb").flexibleLong ?: entry["id"].flexibleLong),
            )
            if (external.isEmpty) return null
            return CatalogItem(
                type = type,
                name = entry["title"].string.orEmpty(),
                ids = external,
                poster = entry["poster"].string?.takeIf { it.startsWith("http") },
                description = entry["description"].string,
                year = CatalogItems.year(entry["release_year"].flexibleLong ?: entry["year"].flexibleLong),
            )
        }
    }
}

/**
 * The id of the public MDBList list [input] names, as a [TrackerCatalog.Kind.PUBLIC_LIST]'s id: `user/slug` from a
 * list's page (`https://mdblist.com/lists/<user>/<slug>`) or as written, or a numeric list id; null for anything else.
 */
internal fun mdblistPublicListId(input: String): String? {
    val text = input.trim()
    if (text.isNotEmpty() && text.all { it in '0'..'9' }) return text
    val path = MDBLIST_LIST_URL.find(text)?.groupValues?.get(1) ?: text
    return path.trimEnd('/').takeIf { MDBLIST_USER_SLUG.matches(it) }
}

private val MDBLIST_LIST_URL = Regex("""mdblist\.com/lists/([^?#]+)""", RegexOption.IGNORE_CASE)
private val MDBLIST_USER_SLUG = Regex("""[A-Za-z0-9][A-Za-z0-9_.-]*/[A-Za-z0-9][A-Za-z0-9_.-]*""")
