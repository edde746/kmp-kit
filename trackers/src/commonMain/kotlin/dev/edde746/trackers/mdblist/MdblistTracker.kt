package dev.edde746.trackers.mdblist

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.ScrobblePolicy
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.HistoryTracker
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.anyNotFound
import dev.edde746.trackers.client.arr
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import dev.edde746.trackers.rowIdentity
import io.ktor.http.encodeURLParameter
import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The MDBList account's write side (api.mdblist.com/docs/, "scrobble" and "sync"), by IMDb and TMDB ids ([mdblistIds]):
 * an item known only by its TVDB id is skipped.
 */
internal class MdblistTracker(api: AccountApi, private val nowEpochSeconds: () -> Long) : HistoryTracker(api) {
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

    /** `null` for a TVDB-only item, which no write could reach. */
    override fun historyRowIdentity(context: TrackerContext): String? = mdblistIds(context.ids)?.let { context.ids.rowIdentity() }

    /** MDBList skips a watch without a date when the item was watched before (`POST /sync/watched`). */
    override fun undatedAt(): Instant = Instant.fromEpochSeconds(nowEpochSeconds())

    override suspend fun scrobble(context: TrackerContext, state: ScrobbleState, progressPercent: Double) {
        val action = when (state) {
            // No seek event, but start upserts the session's progress, so one re-start checkpoints the position.
            ScrobbleState.START, ScrobbleState.SEEK -> "start"
            ScrobbleState.PAUSE -> "pause"
            ScrobbleState.STOP -> "stop"
        }
        // MDBList refuses a progress outside 0–100: clamp rather than lose the report to a rounding overshoot.
        val body = scrobbleBody(context, round(progressPercent.coerceIn(0.0, 100.0) * 100) / 100) ?: return
        api.post("/scrobble/$action", body)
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

    /** MDBList has no per-item rating lookup: `/sync/ratings` pages through every rating, each page split by kind. */
    override suspend fun rating(target: RatingTarget): Int? {
        val ids = ratingIds(target)
        var cursor: String? = null
        do {
            val response = api.get("/sync/ratings", "limit=$RATINGS_PAGE" + cursor?.let { "&cursor=${it.encodeURLParameter()}" }.orEmpty())
            val body = response.jsonObject()
            body[RatingMatch.listName(target.kind)].objects
                .firstOrNull { RatingMatch.entryMatches(target, it, ids) }
                ?.let { return RatingMatch.score(it["rating"]) }
            val next = (body["pagination"].obj?.get("next_cursor").string ?: response.headers["X-Next-Cursor"])
                ?.takeIf { it.isNotEmpty() && it != cursor }
            cursor = next
        } while (next != null)
        return null
    }

    override fun notRated(answer: JsonObject): Boolean = anyNotFound(answer) || !answer["errors"].arr.isNullOrEmpty()

    private companion object {
        /** The most `/sync/ratings` answers at once. */
        const val RATINGS_PAGE = 1000
    }
}
