package dev.edde746.trackers.mal

import dev.edde746.trackers.Log
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.AnimeListSnapshot
import dev.edde746.trackers.client.AnimeListStatus
import dev.edde746.trackers.client.AnimeListTracker
import dev.edde746.trackers.client.flexibleBool
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject

/**
 * The MyAnimeList account's write side: `num_watched_episodes` on the user's list entry
 * once playback crosses the watched threshold, through `PUT /anime/{id}/my_list_status`
 * (myanimelist.net/apiconfig/references/api/v2, "anime_anime_id_my_list_status_put"). Anime only: an item without
 * a MyAnimeList id is skipped. Scores are MyAnimeList's own 1–10.
 */
internal class MalTracker(private val api: AccountApi) : AnimeListTracker() {
    override val service: TrackerService get() = TrackerService.MYANIMELIST

    override val log: Log get() = api.log

    override fun animeId(anime: AnimeIds?): Int? = anime?.mal

    /** Episode total and the viewer's list status in one request. */
    override suspend fun loadSnapshot(animeId: Int): AnimeListSnapshot? {
        val anime = api.getOrNull("/anime/$animeId", "fields=num_episodes,$MAL_LIST_STATUS")?.json().obj ?: return null
        val list = anime["my_list_status"].obj
        return AnimeListSnapshot(
            episodeCount = anime["num_episodes"].flexibleInt?.takeIf { it > 0 },
            listed = list != null,
            rewatching = list?.get("is_rewatching").flexibleBool,
            completed = list?.get("status").string == "completed",
            rewatchCount = list?.get("num_times_rewatched").flexibleInt ?: 0,
            progress = list?.let(::malProgress) ?: 0,
            updatedAt = list?.get("updated_at").string?.let(Instant::parseOrNull),
        )
    }

    override suspend fun saveProgress(animeId: Int, progress: Int, status: AnimeListStatus, rewatchCount: Int?) {
        val fields = mutableListOf("num_watched_episodes" to progress.toString())
        if (status == AnimeListStatus.REWATCHING) {
            // MyAnimeList models a rewatch as the existing status (normally completed) plus is_rewatching: writing
            // status=watching would take the show off the completed list. Fields left out stay as they are.
            fields += "is_rewatching" to "true"
        } else {
            fields += "status" to when (status) {
                AnimeListStatus.PLANNED -> "plan_to_watch"
                AnimeListStatus.COMPLETED -> "completed"
                else -> "watching"
            }
            if (rewatchCount != null) {
                // Finishing a rewatch: back on completed with the count raised.
                fields += "is_rewatching" to "false"
                fields += "num_times_rewatched" to rewatchCount.toString()
            }
        }
        api.put("/anime/$animeId/my_list_status", fields)
        log.d { "mal: list entry $animeId at $progress, ${status.name.lowercase()}" }
    }

    override suspend fun saveScore(animeId: Int, score: Int, plan: Boolean) {
        val fields = mutableListOf("score" to score.toString())
        if (plan) fields += "status" to "plan_to_watch"
        api.put("/anime/$animeId/my_list_status", fields)
    }

    override suspend fun loadScore(animeId: Int): Int? {
        val anime = api.getOrNull("/anime/$animeId", "fields=my_list_status")?.json().obj ?: return null
        return anime["my_list_status"].obj?.get("score").flexibleInt?.takeIf { it > 0 }
    }
}

/**
 * The user's entry with the fields read of it, named (`my_list_status{…}`, encoded): the reference's sample answer to
 * the bare field has no `num_times_rewatched`.
 */
internal const val MAL_LIST_STATUS = "my_list_status%7Bstatus,score,num_episodes_watched,is_rewatching,num_times_rewatched,updated_at%7D"

/**
 * The episodes watched on a list [status]: MyAnimeList documents `num_episodes_watched` on the answer and
 * `num_watched_episodes` on the update form, and some answers carry the latter.
 */
internal fun malProgress(status: JsonObject): Int = (status["num_episodes_watched"] ?: status["num_watched_episodes"]).flexibleInt ?: 0
