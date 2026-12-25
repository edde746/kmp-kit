package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.ScrobblePolicy
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.client.HistoryTracker
import dev.edde746.trackers.client.ItemAddress
import dev.edde746.trackers.client.RatedTitle
import dev.edde746.trackers.client.RatingMatch
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import dev.edde746.trackers.client.toJson
import dev.edde746.trackers.rowIdentity
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * The Simkl account's write side (api.simkl.org/guides/scrobble, …/api-reference/simkl/add-to-history).
 *
 * Simkl takes any external id and prefers its own, which the anime mapping may add to movies and whole titles. An
 * episode goes by its show's external ids alone, numbered as they number it (TVDB-style seasons): Simkl maps that onto
 * its anime entries itself (api.simkl.org/guides/anime, path A, which it recommends to media players), whereas the
 * mapping's Simkl id, which it would resolve first, names one AniDB-style entry those numbers don't count in. Only an
 * episode without external ids or a season, as of newer and smaller anime, goes by its list entry and its number there
 * (path B). The row identity stays on the external ids where there are any, which don't depend on whether a mapping was
 * downloaded.
 */
internal class SimklTracker(api: SimklApi) : HistoryTracker(api) {
    /**
     * Simkl takes 1 POST a second, and going over blocks the token or the client id for longer the more it happens
     * (api.simkl.org/resources/rate-limits).
     */
    override val writeSpacing: Duration get() = 1.seconds

    override val scrobblePolicy: ScrobblePolicy = ScrobblePolicy(
        // Simkl serialises scrobble writes behind a 20-second per-user lock and fails what queues up with a 400.
        resendThrottle = 20.seconds,
        // Simkl wants no call on a seek: the next start, pause or stop carries the position.
        seekThrottle = null,
    )

    override fun ids(external: ExternalIds, anime: AnimeIds?): JsonObject? = simklIds(external, anime)

    /** Simkl takes no IMDb id of an episode (api.simkl.org/api-reference/simkl/add-to-history). */
    override fun episodeIds(external: ExternalIds): JsonObject? = external.copy(imdb = null).toJson().takeIf { it.isNotEmpty() }

    /** An entry's rows are its episodes, which only the entry's own number tells apart in a context without both numbers. */
    override fun historyRowIdentity(context: TrackerContext): String? {
        val entry = context.anime?.let(::simklAnimeIds)?.entries?.first()?.let { (scheme, id) -> "$scheme=$id" }
        val named = address(context)
        if (named is ItemAddress.AnimeEpisode && (context.season == null || context.episode == null)) return "$entry/${named.number}"
        return context.ids.rowIdentity() ?: entry
    }

    /**
     * Has Simkl read a season as TVDB's, which only an anime's needs, or as TMDB's, which may split any show otherwise
     * (api.simkl.org/api-reference/simkl/add-to-history). A scrobble takes neither flag.
     */
    override fun address(context: TrackerContext): ItemAddress? {
        val named = super.address(context)
        if (context.isMovie) return named
        if (named is ItemAddress.Episode) {
            return ItemAddress.Episode(named.ids, named.season, named.number, if (context.tmdbNumbers) "use_tmdb_seasons" else "use_tvdb_anime_seasons")
        }
        val number = context.animeEpisode?.takeIf { it > 0 } ?: return null
        return context.anime?.let(::simklAnimeIds)?.let { ItemAddress.AnimeEpisode(it, number) }
    }

    /**
     * A removal may take the title out of the library, and Simkl then removes its rating too
     * (api.simkl.org/api-reference/simkl/get-activities, "Removal cascade").
     */
    override suspend fun writeHistory(items: List<HistoryItem>, watched: Boolean): List<HistoryItem> =
        super.writeHistory(items, watched).also { if (!watched) ratings.mayHaveChanged() }

    override fun recordsStopFrom(watchedPercent: Int?): Int = minProgress(watchedPercent)

    override suspend fun scrobble(context: TrackerContext, state: ScrobbleState, progressPercent: Double, watchedPercent: Int?) {
        val action = when (state) {
            ScrobbleState.START -> "start"
            ScrobbleState.PAUSE -> "pause"
            ScrobbleState.STOP -> "stop"
            ScrobbleState.SEEK -> return
        }
        val body = scrobbleBody(context, sentPercent(progressPercent)) ?: return
        // Only stop documents a 409: the item was already marked watched within the last hour.
        api.post("/scrobble/$action", body, "min_progress=${minProgress(watchedPercent)}") { TrackerHttp.isOk(it) || state == ScrobbleState.STOP && it == 409 }
        api.log.d { "simkl: scrobble $action ${context.videoId}" }
    }

    /** Of both lists a title may be in ([readRatings]), as one mark. */
    override suspend fun ratingsChangedAt(kind: RatingKind): String? {
        val activities = api.get("/sync/activities").jsonObject()
        val listed = activities[if (kind == RatingKind.MOVIE) "movies" else "tv_shows"].obj
        return activity(listed?.get("rated_at"), activities["anime"].obj?.get("rated_at"))
    }

    /**
     * The user's own scores (`user_rating`) from `/sync/ratings/<type>/1,…,10`, which lists rated items only
     * (api.simkl.org/api-reference/simkl/get-user-ratings). A show may be filed under `shows` or `anime`, a film under
     * `movies` or, as an anime one, under `anime`.
     */
    override suspend fun readRatings(kind: RatingKind): Map<RatingKind, List<RatedTitle>> {
        val movie = kind == RatingKind.MOVIE
        val rated = listOf(if (movie) "movies" else "shows", "anime").flatMap { type ->
            val answer = api.get("/sync/ratings/$type/$ALL_SCORES").json()
            val entries = (answer as? JsonArray)?.objects ?: answer.obj?.get(type).objects
            entries.filter { type != "anime" || isAnimeFilm(it) == movie }.mapNotNull { entry ->
                val ids = RatingMatch.nestedIds(entry["movie"] ?: entry["show"]) ?: RatingMatch.nestedIds(entry)
                val score = RatingMatch.score(entry["user_rating"] ?: entry["rating"])
                if (ids == null || score == null) null else RatedTitle(ids, score)
            }
        }
        return mapOf(kind to rated)
    }

    /** Simkl rates whole movies, shows and anime (api.simkl.org/api-reference/simkl/add-ratings). */
    override fun ratingIds(target: RatingTarget): JsonObject {
        if (target.kind == RatingKind.SEASON || target.kind == RatingKind.EPISODE) {
            throw TrackerException.Unsupported(service, "${target.kind.name.lowercase()} rating")
        }
        return super.ratingIds(target)
    }

    private companion object {
        const val ALL_SCORES = "1,2,3,4,5,6,7,8,9,10"
    }
}

/** Whether an `anime` [entry] is a film, which Simkl files there with a `show` node. */
internal fun isAnimeFilm(entry: JsonObject): Boolean = entry["anime_type"].string == "movie"
