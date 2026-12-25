package dev.edde746.trackers.anilist

import dev.edde746.trackers.AnilistApiClient
import dev.edde746.trackers.Log
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.client.AnimeListSnapshot
import dev.edde746.trackers.client.AnimeListStatus
import dev.edde746.trackers.client.AnimeListTracker
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The AniList account's write side: `SaveMediaListEntry(progress, status)` once
 * playback crosses the watched threshold, keeping a `REPEATING` entry a rewatch instead of setting it back to
 * `CURRENT`. Anime only: an item without an AniList id is skipped.
 *
 * Scores are read and written as `POINT_100` (docs.anilist.co/reference/enum/scoreformat), whatever format the user
 * shows them in: the app's 1–10 is ×10 on the way out and rounded back on the way in.
 */
internal class AnilistTracker(private val api: AnilistApiClient) : AnimeListTracker() {
    override val service: TrackerService get() = TrackerService.ANILIST

    override val log: Log get() = api.log

    override fun animeId(anime: AnimeIds?): Int? = anime?.anilist

    /**
     * AniList takes 90 requests a minute, 30 while it runs degraded as it does now (docs.anilist.co/guide/rate-limiting),
     * and a write is two: the entry's read and its save.
     */
    override val writeSpacing: Duration get() = 4.seconds

    override suspend fun loadSnapshot(animeId: Int): AnimeListSnapshot? {
        val media = api.queryOrNull(SNAPSHOT, buildJsonObject { put("mediaId", animeId) })?.get("Media").obj ?: return null
        val entry = media["mediaListEntry"].obj
        val status = entry?.get("status").string
        return AnimeListSnapshot(
            episodeCount = media["episodes"].flexibleInt?.takeIf { it > 0 },
            listed = entry != null,
            rewatching = status == "REPEATING",
            completed = status == "COMPLETED",
            rewatchCount = entry?.get("repeat").flexibleInt ?: 0,
            progress = entry?.get("progress").flexibleInt ?: 0,
            updatedAt = entry?.get("updatedAt").flexibleLong?.takeIf { it > 0 }?.let(Instant::fromEpochSeconds),
        )
    }

    override suspend fun saveProgress(animeId: Int, progress: Int, status: AnimeListStatus, rewatchCount: Int?) {
        val name = when (status) {
            AnimeListStatus.PLANNED -> "PLANNING"
            AnimeListStatus.WATCHING -> "CURRENT"
            AnimeListStatus.REWATCHING -> "REPEATING"
            AnimeListStatus.COMPLETED -> "COMPLETED"
        }
        // `repeat` is sent only when a rewatch completes: an explicit null's effect is undocumented and must not
        // clear the stored count.
        val variables = buildJsonObject {
            put("mediaId", animeId)
            put("progress", progress)
            put("status", name)
            if (rewatchCount != null) put("repeat", rewatchCount)
        }
        api.query(if (rewatchCount == null) SAVE_PROGRESS else SAVE_PROGRESS_AND_REPEAT, variables)
        log.d { "anilist: list entry $animeId at $progress, $name" }
    }

    override suspend fun saveScore(animeId: Int, score: Int, plan: Boolean) {
        api.query(
            if (plan) PLAN_WITH_SCORE else SAVE_SCORE,
            buildJsonObject {
                put("mediaId", animeId)
                put("scoreRaw", score.coerceIn(0, 10) * 10)
            },
        )
    }

    override suspend fun loadScore(animeId: Int): Int? {
        val media = api.queryOrNull(SCORE, buildJsonObject { put("mediaId", animeId) })?.get("Media").obj ?: return null
        val raw = media["mediaListEntry"].obj?.get("scoreRaw").flexibleInt?.takeIf { it > 0 } ?: return null
        return (raw / 10.0).roundToInt().coerceIn(1, 10)
    }

    private companion object {
        val SNAPSHOT = """
            query(${'$'}mediaId: Int) {
              Media(id: ${'$'}mediaId, type: ANIME) {
                episodes
                mediaListEntry { status repeat progress updatedAt }
              }
            }
        """.trimIndent()

        val SAVE_PROGRESS = """
            mutation(${'$'}mediaId: Int, ${'$'}progress: Int, ${'$'}status: MediaListStatus) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, progress: ${'$'}progress, status: ${'$'}status) { id }
            }
        """.trimIndent()

        val SAVE_PROGRESS_AND_REPEAT = """
            mutation(${'$'}mediaId: Int, ${'$'}progress: Int, ${'$'}status: MediaListStatus, ${'$'}repeat: Int) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, progress: ${'$'}progress, status: ${'$'}status, repeat: ${'$'}repeat) { id }
            }
        """.trimIndent()

        val SAVE_SCORE = """
            mutation(${'$'}mediaId: Int, ${'$'}scoreRaw: Int) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, scoreRaw: ${'$'}scoreRaw) { id }
            }
        """.trimIndent()

        val PLAN_WITH_SCORE = """
            mutation(${'$'}mediaId: Int, ${'$'}scoreRaw: Int) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, scoreRaw: ${'$'}scoreRaw, status: PLANNING) { id }
            }
        """.trimIndent()

        val SCORE = """
            query(${'$'}mediaId: Int) {
              Media(id: ${'$'}mediaId, type: ANIME) {
                mediaListEntry { scoreRaw: score(format: POINT_100) }
              }
            }
        """.trimIndent()
    }
}
