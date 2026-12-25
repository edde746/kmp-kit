package dev.edde746.trackers.anilist

import dev.edde746.trackers.AnilistApiClient
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ApiFailureCategory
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
import dev.edde746.trackers.client.flexibleBool
import dev.edde746.trackers.client.flexibleDouble
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * AniList's rows: the viewer's planning list, which is also writable, and the anime airing now by popularity. Items
 * carry their AniList id alone.
 */
internal class AnilistCatalog(private val api: AnilistApiClient) : TrackerCatalogSource, TrackerWatchlist {
    override val service: TrackerService get() = TrackerService.ANILIST

    /** Sets the status only: saving with a progress would reset the entry's. */
    override suspend fun addToWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val mediaId = buildJsonObject { put("mediaId", anilistId(target)) }
        val media = api.queryOrNull(LIST_ENTRY, mediaId)?.get("Media").obj
            ?: throw TrackerException.Unsupported(service, "watchlist add of a title AniList doesn't know")
        val entry = media["mediaListEntry"].obj
        val status = entry?.get("status").string
        if (status == PLANNING_STATUS) return WatchlistOutcome.DONE
        if (entry != null && (status == "COMPLETED" || watched(entry))) return WatchlistOutcome.KEPT_PROGRESS
        api.query(SET_PLANNING, mediaId)
        return WatchlistOutcome.DONE
    }

    /** `DeleteMediaListEntry` removes the whole entry: progress, score, dates and rewatches. */
    override suspend fun removeFromWatchlist(target: WatchlistTarget): WatchlistOutcome {
        val media = api.queryOrNull(LIST_ENTRY, buildJsonObject { put("mediaId", anilistId(target)) })?.get("Media").obj
        val entry = media?.get("mediaListEntry").obj
        if (entry == null || entry["status"].string != PLANNING_STATUS) return WatchlistOutcome.DONE
        if (watched(entry)) return WatchlistOutcome.KEPT_PROGRESS
        if ((entry["score"].flexibleDouble ?: 0.0) > 0) return WatchlistOutcome.KEPT_SCORE
        val entryId = entry["id"].flexibleLong ?: throw TrackerException.Api(service, 200, ApiFailureCategory.UNREADABLE)
        api.query(DELETE_ENTRY, buildJsonObject { put("id", entryId) })
        return WatchlistOutcome.DONE
    }

    private fun watched(entry: JsonObject): Boolean = (entry["progress"].flexibleInt ?: 0) > 0 || (entry["repeat"].flexibleInt ?: 0) > 0

    private fun anilistId(target: WatchlistTarget): Int =
        target.anime?.anilist ?: throw TrackerException.Unsupported(service, "watchlist item without an AniList id")

    private val viewerLock = Mutex()
    private var viewerId: Long? = null

    override suspend fun catalogs(): List<TrackerCatalog> = listOf(
        TrackerCatalog(service, "planning", TrackerCatalog.Kind.PLANNING, type = null),
        TrackerCatalog(service, "airing", TrackerCatalog.Kind.AIRING, type = null),
    )

    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        return when (catalog.kind) {
            TrackerCatalog.Kind.PLANNING -> planning(page)
            TrackerCatalog.Kind.AIRING -> airing(page)
            else -> throw TrackerException.Unsupported(service, "${catalog.kind} row")
        }
    }

    /**
     * `MediaListCollection` in chunks, newest additions first. Custom lists repeat entries, but an entry hidden from
     * the status lists is on its custom lists only.
     */
    private suspend fun planning(chunk: Int): TrackerCatalogPage {
        val collection = api.query(
            PLANNING,
            buildJsonObject {
                put("userId", viewerId())
                put("chunk", chunk)
                put("perChunk", PLANNING_CHUNK)
            },
        )["MediaListCollection"].obj ?: return TrackerCatalogPage(emptyList(), next = null)
        val items = collection["lists"].objects
            .flatMap { it["entries"].objects }
            .mapNotNull { preview(it["media"].obj) }
            .distinctBy { it.anime?.anilist }
        return TrackerCatalogPage(items, next = if (collection["hasNextChunk"].flexibleBool) (chunk + 1).toString() else null)
    }

    private suspend fun airing(page: Int): TrackerCatalogPage {
        val result = api.query(
            AIRING,
            buildJsonObject {
                put("page", page)
                put("perPage", AIRING_PAGE)
            },
        )["Page"].obj ?: return TrackerCatalogPage(emptyList(), next = null)
        val items = result["media"].objects.mapNotNull(::preview)
        val hasNext = result["pageInfo"].obj?.get("hasNextPage").flexibleBool
        return TrackerCatalogPage(items, next = if (hasNext) (page + 1).toString() else null)
    }

    private suspend fun viewerId(): Long = viewerLock.withLock {
        viewerId ?: (api.query("query { Viewer { id } }")["Viewer"].obj?.get("id").flexibleLong
            ?: throw TrackerException.Api(service, 200)).also { viewerId = it }
    }

    internal companion object {
        const val PLANNING_CHUNK = 500
        const val AIRING_PAGE = 25
        private const val PLANNING_STATUS = "PLANNING"

        fun preview(media: JsonObject?): CatalogItem? {
            val id = CatalogItems.id(media?.get("id").flexibleLong) ?: return null
            val title = media?.get("title").obj
            val cover = media?.get("coverImage").obj
            return CatalogItem(
                type = if (media?.get("format").string == "MOVIE") CatalogType.MOVIE else CatalogType.SERIES,
                name = title?.get("userPreferred").string ?: title?.get("english").string ?: title?.get("romaji").string.orEmpty(),
                anime = AnimeIds(anilist = id),
                poster = cover?.get("extraLarge").string ?: cover?.get("large").string,
                background = media?.get("bannerImage").string,
                year = CatalogItems.year(media?.get("seasonYear").flexibleLong ?: media?.get("startDate").obj?.get("year").flexibleLong),
            )
        }

        private const val MEDIA_FIELDS = "id format seasonYear startDate { year } title { userPreferred english romaji } coverImage { extraLarge large } bannerImage"

        val SET_PLANNING = """
            mutation(${'$'}mediaId: Int) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, status: PLANNING) { id }
            }
        """.trimIndent()

        val LIST_ENTRY = """
            query(${'$'}mediaId: Int) {
              Media(id: ${'$'}mediaId, type: ANIME) { id mediaListEntry { id status progress repeat score } }
            }
        """.trimIndent()

        val DELETE_ENTRY = """
            mutation(${'$'}id: Int) {
              DeleteMediaListEntry(id: ${'$'}id) { deleted }
            }
        """.trimIndent()

        val PLANNING = """
            query(${'$'}userId: Int!, ${'$'}chunk: Int, ${'$'}perChunk: Int) {
              MediaListCollection(userId: ${'$'}userId, type: ANIME, status: PLANNING, sort: [ADDED_TIME_DESC], chunk: ${'$'}chunk, perChunk: ${'$'}perChunk) {
                hasNextChunk
                lists { entries { media { $MEDIA_FIELDS } } }
              }
            }
        """.trimIndent()

        val AIRING = """
            query(${'$'}page: Int, ${'$'}perPage: Int) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { hasNextPage }
                media(type: ANIME, isAdult: false, status: RELEASING, sort: [POPULARITY_DESC]) { $MEDIA_FIELDS }
              }
            }
        """.trimIndent()
    }
}
