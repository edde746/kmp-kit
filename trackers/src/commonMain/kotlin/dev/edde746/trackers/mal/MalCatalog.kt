package dev.edde746.trackers.mal

import dev.edde746.trackers.AnimeIds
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
import dev.edde746.trackers.client.flexibleBool
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.orNullIfUnknown
import dev.edde746.trackers.client.string
import kotlinx.serialization.json.JsonObject

/**
 * MyAnimeList's rows: the user's plan-to-watch list, which is also writable, and the airing ranking. Items carry their
 * MyAnimeList id alone.
 */
internal class MalCatalog(private val api: AccountApi) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.MYANIMELIST

    override suspend fun addToWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val id = malId(target)
        val anime = anime(id) ?: throw TrackerException.Unsupported(service, "watchlist add of a title MyAnimeList doesn't know")
        val entry = anime["my_list_status"].obj
        val status = entry?.get("status").string
        if (status == PLAN_TO_WATCH) return WatchlistOutcome.DONE
        if (entry != null && (status == "completed" || watched(entry))) return WatchlistOutcome.KEPT_PROGRESS
        api.put("/anime/$id/my_list_status", listOf("status" to PLAN_TO_WATCH))
        return WatchlistOutcome.DONE
    }

    /** MyAnimeList only deletes whole list entries, with their progress, score and dates. An entry already gone is success. */
    override suspend fun removeFromWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val id = malId(target)
        val entry = anime(id)?.get("my_list_status").obj
        if (entry == null || entry["status"].string != PLAN_TO_WATCH) return WatchlistOutcome.DONE
        if (watched(entry)) return WatchlistOutcome.KEPT_PROGRESS
        if ((entry["score"].flexibleInt ?: 0) > 0) return WatchlistOutcome.KEPT_SCORE
        orNullIfUnknown { api.delete("/anime/$id/my_list_status") }
        return WatchlistOutcome.DONE
    }

    /** The anime with the user's entry; `null` for an unknown id. */
    private suspend fun anime(id: Int): JsonObject? = api.getOrNull("/anime/$id", "fields=$MAL_LIST_STATUS")?.jsonObject()

    private fun watched(entry: JsonObject): Boolean =
        malProgress(entry) > 0 || (entry["num_times_rewatched"].flexibleInt ?: 0) > 0 || entry["is_rewatching"].flexibleBool

    private fun malId(target: WatchlistTarget): Int =
        target.anime?.mal ?: throw TrackerException.Unsupported(service, "watchlist item without a MyAnimeList id")

    override suspend fun catalogs(): List<TrackerCatalog> = listOf(
        TrackerCatalog(service, "planning", TrackerCatalog.Kind.PLANNING, type = null),
        TrackerCatalog(service, "airing", TrackerCatalog.Kind.AIRING, type = null),
    )

    /** `{data: [{node}], paging: {next}}`, paged by offset (myanimelist.net/apiconfig/references/api/v2). */
    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val (path, query) = when (catalog.kind) {
            // The user's own list, so NSFW entries stay.
            TrackerCatalog.Kind.PLANNING -> "/users/@me/animelist" to "status=plan_to_watch&sort=list_updated_at&nsfw=true"
            TrackerCatalog.Kind.AIRING -> "/anime/ranking" to "ranking_type=airing"
            else -> throw TrackerException.Unsupported(service, "${catalog.kind} row")
        }
        val body = api.get(path, "$query&limit=$PAGE_SIZE&offset=$offset&fields=$FIELDS").jsonObject()
        val items = body["data"].objects.mapNotNull { preview(it["node"].obj) }
        val hasNext = body["paging"].obj?.get("next").string != null
        return TrackerCatalogPage(items, next = if (hasNext) (offset + PAGE_SIZE).toString() else null)
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val PLAN_TO_WATCH = "plan_to_watch"
        const val FIELDS = "id,title,main_picture,start_season,synopsis,media_type"

        fun preview(node: JsonObject?): CatalogItem? {
            val id = CatalogItems.id(node?.get("id").flexibleLong) ?: return null
            val picture = node?.get("main_picture").obj
            return CatalogItem(
                type = if (node?.get("media_type").string == "movie") CatalogType.MOVIE else CatalogType.SERIES,
                name = node?.get("title").string.orEmpty(),
                anime = AnimeIds(mal = id),
                poster = picture?.get("large").string ?: picture?.get("medium").string,
                description = node?.get("synopsis").string,
                year = CatalogItems.year(node?.get("start_season").obj?.get("year").flexibleLong),
            )
        }
    }
}
