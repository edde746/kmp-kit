package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.ApiFailureCategory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.catalog.CatalogItems
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogPage
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.catalog.TrackerWatchlist
import dev.edde746.trackers.catalog.WatchlistOutcome
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.anyNotFound
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Simkl's plan-to-watch as two rows, movies and series (anime included in both, by its kind), from
 * `/sync/all-items/<type>/plantowatch` (api.simkl.org/api-reference/simkl/get-all-items), and writable. The list comes
 * whole, in one page.
 */
internal class SimklCatalog(private val api: SimklApi) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.SIMKL

    /**
     * api.simkl.org/api-reference/simkl/add-to-list. Simkl answers 201 whatever it resolved, listing under `not_found`
     * what it couldn't: then the title isn't on the list.
     */
    override suspend fun addToWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val ids = ids(target)
        filed(target, ids)?.let { return it }
        val answer = api.post(
            "/sync/add-to-list",
            write(target) {
                put("to", "plantowatch")
                put("ids", ids)
            },
        ).fields()
        if (anyNotFound(answer)) throw unknown()
        return WatchlistOutcome.DONE
    }

    /**
     * What an add of [target] comes to without a write: it is on plan-to-watch already, or on another list with
     * something watched; `null` when it is to be added. `/sync/watched` answers both for one title
     * (api.simkl.org/api-reference/simkl/get-watched).
     */
    private suspend fun filed(target: WatchlistTarget, ids: JsonObject): WatchlistOutcome? {
        val lookup = buildJsonArray {
            addJsonObject {
                put("type", if (target.isMovie) "movie" else "show")
                put("ids", ids)
            }
        }
        val item = api.request(HttpMethod.Post, "/sync/watched", "extended=counters", ApiBody.json(lookup)).json().objects.firstOrNull()
        if (item?.get("result").string == "not_found") throw unknown()
        return when (item?.get("list").string) {
            null -> null
            "plantowatch" -> WatchlistOutcome.DONE
            "completed" -> WatchlistOutcome.KEPT_PROGRESS
            else -> WatchlistOutcome.KEPT_PROGRESS.takeIf { watched(item?.get("last_watched_at").string, item?.get("episodes_watched").flexibleInt) }
        }
    }

    private fun unknown() = TrackerException.Unsupported(service, "watchlist add of a title Simkl doesn't know")

    /**
     * Simkl has no remove-from-list call: removing the item from history drops it from the library, history and score
     * included. The item goes by the Simkl id of the entry that was checked: the seasons of an anime share the rest.
     */
    override suspend fun removeFromWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val ids = ids(target)
        val entry = planned(target.isMovie).firstOrNull { RatingMatch.idsMatch(media(it)?.get("ids").obj, ids) } ?: return WatchlistOutcome.DONE
        if (watched(entry["last_watched_at"].string, entry["watched_episodes_count"].flexibleInt)) return WatchlistOutcome.KEPT_PROGRESS
        if (entry["user_rating"].flexibleInt != null) return WatchlistOutcome.KEPT_SCORE
        val simkl = media(entry)?.get("ids").obj?.get("simkl").flexibleLong ?: throw TrackerException.Api(service, 200, ApiFailureCategory.UNREADABLE)
        api.post("/sync/history/remove", write(target) { put("ids", buildJsonObject { put("simkl", simkl) }) })
        return WatchlistOutcome.DONE
    }

    private fun watched(lastWatchedAt: String?, episodes: Int?): Boolean = lastWatchedAt != null || (episodes ?: 0) > 0

    private fun ids(target: WatchlistTarget): JsonObject =
        simklIds(target.ids, target.anime) ?: throw TrackerException.Unsupported(service, "watchlist item without ids")

    /** A write's body for the one [item]. */
    private fun write(target: WatchlistTarget, item: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        putJsonArray(if (target.isMovie) "movies" else "shows") { addJsonObject(item) }
    }

    override suspend fun catalogs(): List<TrackerCatalog> = listOf(
        TrackerCatalog(service, "plantowatch.movie", TrackerCatalog.Kind.PLAN_TO_WATCH, CatalogType.MOVIE),
        TrackerCatalog(service, "plantowatch.series", TrackerCatalog.Kind.PLAN_TO_WATCH, CatalogType.SERIES),
    )

    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        if (catalog.kind != TrackerCatalog.Kind.PLAN_TO_WATCH) throw TrackerException.Unsupported(service, "${catalog.kind} row")
        val type = if (catalog.type == CatalogType.MOVIE) CatalogType.MOVIE else CatalogType.SERIES
        return TrackerCatalogPage(planned(movies = type == CatalogType.MOVIE).mapNotNull { preview(media(it), type) }, next = null)
    }

    /** The plan-to-watch entries that are films, or series. */
    private suspend fun planned(movies: Boolean): List<JsonObject> =
        entries(if (movies) "movies" else "shows") +
            entries("anime", if (movies) "anime_type=movies" else "").filter { isAnimeFilm(it) == movies }

    private suspend fun entries(type: String, query: String = ""): List<JsonObject> =
        api.get("/sync/all-items/$type/plantowatch", query).json().obj?.get(type).objects

    private companion object {
        fun media(entry: JsonObject): JsonObject? = (entry["movie"] ?: entry["show"]).obj

        /** A Simkl media object; ids are strings except `simkl` (api.simkl.org/conventions/standard-media-objects). */
        fun preview(media: JsonObject?, type: CatalogType): CatalogItem? {
            if (media == null) return null
            val ids = media["ids"].obj ?: return null
            val external = ExternalIds(
                imdb = CatalogItems.imdb(ids["imdb"].string),
                tmdb = CatalogItems.id(ids["tmdb"].flexibleLong),
                tvdb = CatalogItems.id(ids["tvdb"].flexibleLong),
            )
            val anime = AnimeIds(
                simkl = CatalogItems.id(ids["simkl"].flexibleLong),
                kitsu = CatalogItems.id(ids["kitsu"].flexibleLong),
                mal = CatalogItems.id(ids["mal"].flexibleLong),
                anilist = CatalogItems.id(ids["anilist"].flexibleLong),
                anidb = CatalogItems.id(ids["anidb"].flexibleLong),
            ).takeUnless { it.isEmpty }
            if (external.isEmpty && anime == null) return null
            return CatalogItem(
                type = type,
                name = media["title"].string.orEmpty(),
                ids = external,
                anime = anime,
                poster = media["poster"].string?.takeIf { it.isNotEmpty() }?.let { "https://simkl.in/posters/${it}_m.webp" },
                year = CatalogItems.year(media["year"].flexibleLong),
            )
        }
    }
}
