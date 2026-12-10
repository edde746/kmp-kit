package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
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
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.anyNotFound
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Simkl's plan-to-watch as two rows, movies and series (anime included), from `/sync/all-items/<type>/plantowatch`
 * (api.simkl.org/api-reference/simkl/get-all-items), and writable. The list comes whole, in one page.
 */
internal class SimklCatalog(private val api: SimklApi) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.SIMKL

    /**
     * api.simkl.org/api-reference/simkl/add-to-list. Simkl answers 201 whatever it resolved, listing under `not_found`
     * what it couldn't: then the title isn't on the list.
     */
    override suspend fun addToWatchlist(target: WatchlistTarget) {
        val ids = ids(target)
        val answer = api.post(
            "/sync/add-to-list",
            buildJsonObject {
                put(bucket(target), buildJsonArray {
                    add(buildJsonObject {
                        put("to", "plantowatch")
                        put("ids", ids)
                    })
                })
            },
        ).fields()
        if (anyNotFound(answer)) throw TrackerException.Unsupported(service, "watchlist add of a title Simkl doesn't know")
    }

    /**
     * Simkl has no remove-from-list call: removing the item from history drops it from the library, history included.
     * So plan-to-watch is read again first, and an item that moved on (watching, completed) is left alone.
     */
    override suspend fun removeFromWatchlist(target: WatchlistTarget) {
        val ids = ids(target)
        val planned = if (target.isMovie) {
            entries("movies").map { it["movie"] }
        } else {
            entries("shows").map { it["show"] } + entries("anime").map { it["show"] }
        }
        if (planned.none { RatingMatch.idsMatch(RatingMatch.nestedIds(it), ids) }) return
        api.post("/sync/history/remove", buildJsonObject { put(bucket(target), buildJsonArray { add(buildJsonObject { put("ids", ids) }) }) })
    }

    private fun ids(target: WatchlistTarget): JsonObject =
        simklIds(target.ids, target.anime) ?: throw TrackerException.Unsupported(service, "watchlist item without ids")

    private fun bucket(target: WatchlistTarget): String = if (target.isMovie) "movies" else "shows"

    override suspend fun catalogs(): List<TrackerCatalog> = listOf(
        TrackerCatalog(service, "plantowatch.movie", TrackerCatalog.Kind.PLAN_TO_WATCH, CatalogType.MOVIE),
        TrackerCatalog(service, "plantowatch.series", TrackerCatalog.Kind.PLAN_TO_WATCH, CatalogType.SERIES),
    )

    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        if (catalog.kind != TrackerCatalog.Kind.PLAN_TO_WATCH) throw TrackerException.Unsupported(service, "${catalog.kind} row")
        val items = if (catalog.type == CatalogType.MOVIE) {
            entries("movies").mapNotNull { preview(it["movie"].obj, CatalogType.MOVIE) }
        } else {
            entries("shows").mapNotNull { preview(it["show"].obj, CatalogType.SERIES) } +
                entries("anime").mapNotNull { entry ->
                    preview(entry["show"].obj, if (entry["anime_type"].string == "movie") CatalogType.MOVIE else CatalogType.SERIES)
                }
        }
        return TrackerCatalogPage(items, next = null)
    }

    private suspend fun entries(type: String): List<JsonObject> =
        api.get("/sync/all-items/$type/plantowatch").json().obj?.get(type).objects

    private companion object {
        /** A Simkl media object; ids are strings except `simkl` (api.simkl.org/conventions/standard-media-objects). */
        fun preview(media: JsonObject?, type: CatalogType): CatalogItem? {
            if (media == null) return null
            val ids = media["ids"].obj ?: return null
            val external = ExternalIds(imdb = CatalogItems.imdb(ids["imdb"].string), tmdb = CatalogItems.id(ids["tmdb"].flexibleLong))
            val anime = AnimeIds(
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
