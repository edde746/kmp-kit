package dev.edde746.trackers.mdblist

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.ScrobblePolicy
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.HistoryTracker
import dev.edde746.trackers.client.ItemAddress
import dev.edde746.trackers.client.RatedTitle
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.anyNotFound
import dev.edde746.trackers.client.arr
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import dev.edde746.trackers.client.unknownEpisodes
import dev.edde746.trackers.rowIdentity
import io.ktor.http.encodeURLParameter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The MDBList account's write side (api.mdblist.com/docs/, "scrobble" and "sync"), by IMDb and TMDB ids ([mdblistIds]):
 * an item known only by its TVDB id is skipped, but for an episode's history, which goes by its own TMDB or TVDB id.
 */
internal class MdblistTracker(api: AccountApi, private val app: TrackerApp, private val nowEpochSeconds: () -> Long) : HistoryTracker(api) {
    /**
     * MDBList takes 300 writes in each 5-minute window, and 1,000 requests a day on its free tier
     * (api.mdblist.com/docs/, "Rate limits").
     */
    override val writeSpacing: Duration get() = 1.seconds

    override val scrobblePolicy: ScrobblePolicy = ScrobblePolicy(
        // MDBList documents no per-item cooldown; this mirrors Trakt's conservative window.
        resendThrottle = 30.seconds,
        seekThrottle = 5.seconds,
    )

    override val historyPath: String get() = "/sync/watched"

    override fun ids(external: ExternalIds, anime: AnimeIds?): JsonObject? = mdblistIds(external)

    /** A removal lists the episodes it doesn't know by their own ids under `errors` (`POST /sync/watched/remove`). */
    override fun unknown(
        answer: JsonObject,
        items: List<HistoryItem>,
        watched: Boolean,
        address: (TrackerContext) -> ItemAddress?,
    ): List<HistoryItem> {
        val notFound = super.unknown(answer, items, watched, address)
        val errors = answer["errors"].arr
        if (watched || errors == null) return notFound
        return (notFound + unknownEpisodes(errors, items, address)).distinct()
    }

    /** `null` for a TVDB-only item, which no write could reach by its title. */
    override fun titleIdentity(context: TrackerContext): String? = mdblistIds(context.ids)?.let { context.ids.rowIdentity() }

    /** MDBList skips a watch without a date when the item was watched before (`POST /sync/watched`). */
    override fun undatedAt(): Instant = Instant.fromEpochSeconds(nowEpochSeconds())

    override fun recordsStopFrom(watchedPercent: Int?): Int = minProgress(watchedPercent)

    /**
     * The second version, whose starts and pauses never record a watch. The app's name lets a start keep the position of
     * the title the same app left playing.
     */
    override suspend fun scrobble(context: TrackerContext, state: ScrobbleState, progressPercent: Double, watchedPercent: Int?) {
        val action = when (state) {
            // No seek event, but start upserts the session's progress, so one re-start checkpoints the position.
            ScrobbleState.START, ScrobbleState.SEEK -> "start"
            ScrobbleState.PAUSE -> "pause"
            ScrobbleState.STOP -> "stop"
        }
        val body = scrobbleBody(context, sentPercent(progressPercent)) ?: return
        val named = JsonObject(body + mapOf("app_name" to JsonPrimitive(app.name), "app_version" to JsonPrimitive(app.version)))
        api.post("/v2/scrobble/$action", named, "min_progress=${minProgress(watchedPercent)}") {
            // A stop within a day of the item's last watch: already recorded.
            TrackerHttp.isOk(it) || state == ScrobbleState.STOP && it == 409
        }
        api.log.d { "mdblist: scrobble ${state.name.lowercase()} ${context.videoId}" }
    }

    /** The episode nests inside the show as `show.season.episode`, unlike Trakt's and Simkl's sibling `episode`. */
    override fun JsonObjectBuilder.putEpisode(show: JsonObject, season: Int, episode: Int) {
        put("show", buildJsonObject {
            put("ids", show)
            put("season", buildJsonObject {
                put("number", season)
                put("episode", buildJsonObject { put("number", episode) })
            })
        })
    }

    /**
     * One time for the ratings of every kind, which a removed one doesn't move: only the journal's does, and it moves
     * with watches too.
     */
    override suspend fun ratingsChangedAt(kind: RatingKind): String? {
        val activities = api.get("/sync/last_activities").jsonObject()
        return activity(activities["rated_at"], activities["journal_at"])
    }

    /** MDBList has no per-item rating lookup: `/sync/ratings` pages through every rating, each page split by kind. */
    override suspend fun readRatings(kind: RatingKind): Map<RatingKind, List<RatedTitle>> {
        val rated = RatingKind.entries.associateWith { ArrayList<RatedTitle>() }
        var cursor: String? = null
        do {
            val response = api.get("/sync/ratings", "limit=$RATINGS_PAGE" + cursor?.let { "&cursor=${it.encodeURLParameter()}" }.orEmpty())
            val body = response.jsonObject()
            for ((listed, titles) in rated) {
                body[RatingMatch.listName(listed)].objects.mapNotNullTo(titles) { RatingMatch.rated(listed, it) }
            }
            val next = (body["pagination"].obj?.get("next_cursor").string ?: response.headers["X-Next-Cursor"])
                ?.takeIf { it.isNotEmpty() && it != cursor }
            cursor = next
        } while (next != null)
        return rated
    }

    override fun notRated(answer: JsonObject): Boolean = anyNotFound(answer) || !answer["errors"].arr.isNullOrEmpty()

    private companion object {
        /** The most `/sync/ratings` answers at once. */
        const val RATINGS_PAGE = 1000
    }
}
