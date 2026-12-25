package dev.edde746.trackers.client

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.EpisodeHistory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.RealtimeScrobble
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.rowIdentity
import kotlin.math.floor
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The write side Trakt, Simkl and MDBList share. Playback goes out live through `/scrobble/start`, `/pause` and
 * `/stop`; each service then decides watched state by the same rule: a stop at 80%, or at the caller's threshold where
 * it takes one ([recordsStopFrom]), records the watch, below that it keeps a resume point. The history endpoint carries
 * the marks that never pass through the player: manual, replays of failed writes, and a stop below that percentage which
 * the caller counts as watched.
 */
internal abstract class HistoryTracker(protected val api: AccountApi) : RealtimeScrobble, EpisodeHistory, Rating {
    override val service: TrackerService get() = api.service

    override val needsAnimeIds: Boolean get() = false

    /** Where watches go; removals go to its `/remove`. */
    protected open val historyPath: String get() = "/sync/history"

    /** The service's id block for a title, `null` when it can't name it. [anime] is `null` for an episode's show. */
    protected abstract fun ids(external: ExternalIds, anime: AnimeIds?): JsonObject?

    /** The date of a watch sent without one, `null` to leave it to the service. */
    protected open fun undatedAt(): Instant? = null

    /** Those of an episode's own ids the service takes. */
    protected open fun episodeIds(external: ExternalIds): ExternalIds = external.copy(imdb = null)

    /** How a write or scrobble names [context]'s item; `null` when it can't, and nothing goes out for it. */
    protected open fun address(context: TrackerContext): ItemAddress? {
        if (context.isMovie) return ids(context.ids, context.anime)?.let(ItemAddress::Movie)
        val season = context.season ?: return null
        val episode = context.episode ?: return null
        return ids(context.ids, null)?.let { ItemAddress.Episode(it, season, episode) }
    }

    /** How a history write names [context]'s item: an episode by its own ids where the service takes one of them. */
    private fun historyAddress(context: TrackerContext): ItemAddress? {
        val own = if (context.isMovie) null else context.episodeIds?.let(::episodeIds)?.toJson()
        return if (own.isNullOrEmpty()) address(context) else ItemAddress.EpisodeById(own)
    }

    /** [historyRowIdentity] of an item [address] names. */
    protected open fun titleIdentity(context: TrackerContext): String? = context.ids.rowIdentity()

    /** An episode only its own ids name goes by them: its numbers, which tell a show's rows apart, are missing or useless. */
    final override fun historyRowIdentity(context: TrackerContext): String? {
        if (historyAddress(context) !is ItemAddress.EpisodeById || address(context) != null) return titleIdentity(context)
        return context.episodeIds?.let(::episodeIds)?.rowIdentity()?.let { "episode:$it" }
    }

    override suspend fun markWatched(context: TrackerContext, watchedAt: Instant?) = mark(HistoryItem(context, watchedAt), watched = true)

    override suspend fun markUnwatched(context: TrackerContext, unwatchedAt: Instant?) = mark(HistoryItem(context), watched = false)

    /**
     * One item's write. An episode the service doesn't know by its own ids, as a new one may be, goes by its numbers
     * then, but only by TMDB's: whose the others are isn't known, and the service may have another episode there.
     */
    private suspend fun mark(item: HistoryItem, watched: Boolean) {
        if (writeHistory(listOf(item), watched).isEmpty()) return
        if (historyAddress(item.context) !is ItemAddress.EpisodeById) return
        if (!item.context.tmdbNumbers || address(item.context) !is ItemAddress.Episode) return
        // Two writes: the limit applies between them too.
        delay(writeSpacing)
        writeHistory(listOf(item.copy(context = item.context.copy(episodeIds = null))), watched)
    }

    /** The services answer 2xx whatever they resolved, listing under `not_found` what they couldn't. */
    override suspend fun writeHistory(items: List<HistoryItem>, watched: Boolean): List<HistoryItem> {
        val body = historyBody(items, dated = watched, undatedAt(), ::historyAddress) ?: return emptyList()
        val answer = api.post(if (watched) historyPath else "$historyPath/remove", body).fields()
        api.log.d { "${service.id}: marked ${if (watched) "watched" else "unwatched"} ${items.joinToString { it.context.videoId }}" }
        val rejected = unknown(answer, items, watched, ::historyAddress)
        if (rejected.isNotEmpty()) api.log.w { "${service.id}: not found ${rejected.joinToString { it.context.videoId }}" }
        return rejected
    }

    /** The [items] the [answer] to a history write says the service doesn't know. */
    protected open fun unknown(
        answer: JsonObject,
        items: List<HistoryItem>,
        watched: Boolean,
        address: (TrackerContext) -> ItemAddress?,
    ): List<HistoryItem> = notFound(answer, items, address)

    override suspend fun reconcileWatchedAfterStop(context: TrackerContext, progressPercent: Double, watchedPercent: Int?) {
        // From there up the stop already recorded the watch, if it could name the item; a history write would record a second.
        if (progressPercent >= recordsStopFrom(watchedPercent) && address(context) != null) return
        markWatched(context)
    }

    /** The percentage from which the service records a stop for a caller that counts a watch from [watchedPercent]. */
    protected open fun recordsStopFrom(watchedPercent: Int?): Int = SCROBBLE_WATCHED_PERCENT

    protected val ratings = KeptRatings(api.clock, { ratingsChangedAt(it) }, { readRatings(it) })

    /** When the service's activities say the account's ratings of [kind] last changed ([activity]). */
    protected abstract suspend fun ratingsChangedAt(kind: RatingKind): String?

    /** The account's ratings of [kind], all pages of them, and of the other kinds that come with it. */
    protected abstract suspend fun readRatings(kind: RatingKind): Map<RatingKind, List<RatedTitle>>

    override suspend fun rating(target: RatingTarget): Int? = ratings.score(target, ratingIds(target))

    override suspend fun rate(target: RatingTarget, score: Int) {
        val ids = ratingIds(target)
        val given = score.coerceIn(1, 10)
        val answer = api.post("/sync/ratings", RatingMatch.body(target, ids, given)).fields()
        if (notRated(answer)) throw TrackerException.Unsupported(service, "rating of a title the service doesn't know")
        ratings.wrote(target, ids, given)
    }

    override suspend fun clearRating(target: RatingTarget) {
        val ids = ratingIds(target)
        api.post("/sync/ratings/remove", RatingMatch.body(target, ids))
        ratings.wrote(target, ids, score = null)
    }

    /** Whether the 2xx [answer] to a rating of one title says it wasn't rated. */
    protected open fun notRated(answer: JsonObject): Boolean = anyNotFound(answer)

    /** @throws TrackerException.Unsupported when the service can't name [target]. */
    protected open fun ratingIds(target: RatingTarget): JsonObject {
        val numbered = when (target.kind) {
            RatingKind.MOVIE, RatingKind.SHOW -> true
            RatingKind.SEASON -> target.season != null
            RatingKind.EPISODE -> target.season != null && target.episode != null
        }
        if (!numbered) throw TrackerException.Unsupported(service, "${target.kind.name.lowercase()} rating without its number")
        return ids(target.ids, target.anime) ?: throw TrackerException.Unsupported(service, "rating without the service's ids")
    }

    /** A scrobble's body; `null` when the item can't be named. */
    protected fun scrobbleBody(context: TrackerContext, progress: Double): JsonObject? {
        val named = address(context) ?: return null
        return buildJsonObject {
            put("progress", progress)
            when (named) {
                is ItemAddress.Movie -> put("movie", buildJsonObject { put("ids", named.ids) })
                is ItemAddress.EpisodeById -> put("episode", buildJsonObject { put("ids", named.ids) })
                is ItemAddress.Episode -> putEpisode(named.ids, named.season, named.number)
                is ItemAddress.AnimeEpisode -> {
                    put("anime", buildJsonObject { put("ids", named.ids) })
                    put("episode", buildJsonObject { put("number", named.number) })
                }
            }
        }
    }

    /** The scrobbled episode under its [show]'s ids. */
    protected open fun JsonObjectBuilder.putEpisode(show: JsonObject, season: Int, episode: Int) {
        put("show", buildJsonObject { put("ids", show) })
        put("episode", buildJsonObject {
            put("season", season)
            put("number", episode)
        })
    }

    protected companion object {
        /**
         * Activity [times] as one mark to compare, `null` when the answer lacks one of them: an activity that never
         * happened (`null` in the answer) is a time too.
         */
        fun activity(vararg times: JsonElement?): String? = if (null in times) null else times.joinToString()

        /**
         * A position as Simkl and MDBList take it: 0 to 100 with at most two decimals, cut rather than rounded, so one
         * short of a threshold, which is a whole number, never reaches it.
         */
        fun sentPercent(progressPercent: Double): Double = floor(progressPercent.coerceIn(0.0, 100.0) * 100) / 100

        private const val SCROBBLE_WATCHED_PERCENT = 80

        /** [recordsStopFrom] of a service whose scrobbles take the threshold as `min_progress`: 50 to 100 (Simkl, MDBList). */
        fun minProgress(watchedPercent: Int?): Int = watchedPercent?.coerceIn(50, 100) ?: SCROBBLE_WATCHED_PERCENT
    }
}
