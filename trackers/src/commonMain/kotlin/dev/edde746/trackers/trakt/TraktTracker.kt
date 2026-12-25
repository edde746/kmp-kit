package dev.edde746.trackers.trakt

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.ScrobblePolicy
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.HistoryTracker
import dev.edde746.trackers.client.RatedTitle
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.toJson
import dev.edde746.trackers.rowIdentity
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/**
 * The Trakt account's write side. Items are matched by the show's or movie's external ids; an episode by its show plus
 * the season and episode number, which works even before Trakt lists the episode itself, or in the history by its own
 * ids where the caller has them.
 */
internal class TraktTracker(api: AccountApi) : HistoryTracker(api) {
    /** Trakt takes one authenticated POST, PUT or DELETE per second per user (developer.trakt.tv/docs/rate-limiting). */
    override val writeSpacing: Duration get() = 1.seconds

    override val scrobblePolicy: ScrobblePolicy = ScrobblePolicy(
        // Trakt allows one scrobble per item per window and answers the rest with 409, so a re-sent start waits.
        resendThrottle = 30.seconds,
        // A slider drag emits many positions; one checkpoint per window reaches Trakt.
        seekThrottle = 5.seconds,
        startPercent = FIRST_SAVED_PERCENT,
    )

    override fun ids(external: ExternalIds, anime: AnimeIds?): JsonObject? = external.toJson().takeIf { it.isNotEmpty() }

    override fun episodeIds(external: ExternalIds): JsonObject? = external.toJson().takeIf { it.isNotEmpty() }

    override fun historyRowIdentity(context: TrackerContext): String? = context.ids.rowIdentity()

    override suspend fun scrobble(context: TrackerContext, state: ScrobbleState, progressPercent: Double, watchedPercent: Int?) {
        val body = scrobbleBody(context, progressPercent) ?: return
        when (state) {
            ScrobbleState.START -> scrobble("start", body)
            ScrobbleState.PAUSE -> pause(body, progressPercent)
            // Trakt has no seek event. Official clients checkpoint with pause + start at the new position; without it
            // "resume on another device" keeps the pre-seek position until the next pause or stop.
            ScrobbleState.SEEK -> {
                pause(body, progressPercent)
                // Two writes: the limit applies between them too. One channel entry, so shedding never splits the pair.
                delay(writeSpacing)
                scrobble("start", body)
            }
            // A stop below 1% answers 422 and saves nothing: as good as sent.
            ScrobbleState.STOP -> scrobble("stop", body, savesNothing = progressPercent < FIRST_SAVED_PERCENT)
        }
        api.log.d { "trakt: scrobble ${state.name.lowercase()} ${context.videoId}" }
    }

    /** Trakt keeps no resume point below 1% or from 80% on, and answers a pause there with a 422 too. */
    private suspend fun pause(body: JsonObject, percent: Double) =
        scrobble("pause", body, savesNothing = percent < FIRST_SAVED_PERCENT || percent >= recordsStopFrom(null))

    /** Trakt takes one scrobble per item within its window and answers the rest with a 409: already recorded. */
    private suspend fun scrobble(action: String, body: JsonObject, savesNothing: Boolean = false) {
        api.post("/scrobble/$action", body) { TrackerHttp.isOk(it) || it == 409 || savesNothing && it == 422 }
    }

    override suspend fun ratingsChangedAt(kind: RatingKind): String? =
        activity(api.get("/sync/last_activities").jsonObject()[RatingMatch.listName(kind)].obj?.get("rated_at"))

    /** Trakt has no per-item lookup: `/sync/ratings/{type}` pages through every rating, ten at a time unless asked for more. */
    override suspend fun readRatings(kind: RatingKind): Map<RatingKind, List<RatedTitle>> {
        val rated = ArrayList<RatedTitle>()
        var page = 0
        do {
            page++
            val response = api.get("/sync/ratings/${RatingMatch.listName(kind)}", "page=$page&limit=$RATINGS_PAGE")
            response.jsonArray().objects.mapNotNullTo(rated) { RatingMatch.rated(kind, it) }
        } while (TraktCatalog.hasNext(response, page))
        return mapOf(kind to rated)
    }

    private companion object {
        /** The most Trakt answers at once. */
        const val RATINGS_PAGE = 250

        /** Trakt ignores a stop or pause before it. */
        const val FIRST_SAVED_PERCENT = 1.0
    }
}
