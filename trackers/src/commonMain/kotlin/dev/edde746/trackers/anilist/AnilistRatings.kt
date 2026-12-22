package dev.edde746.trackers.anilist

import dev.edde746.trackers.AnilistApiClient
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.client.flexibleDouble
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.ratings.RatingSource
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.ratings.TitleRating
import dev.edde746.trackers.ratings.TrackerRatingsSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * AniList's average score of an anime, 0–100 (the `Media` query's `averageScore`, docs.anilist.co/guide/graphql/
 * queries/media), by its AniList id or else its MyAnimeList id (`idMal`). AniList gives no vote count for it.
 */
internal class AnilistRatings(private val api: AnilistApiClient) : TrackerRatingsSource {
    override val service: TrackerService get() = TrackerService.ANILIST

    override val needsAnimeIds: Boolean get() = true

    override suspend fun ratings(title: RatingTitle): List<TitleRating> {
        val anime = title.anime ?: return emptyList()
        val variables = buildJsonObject {
            when {
                anime.anilist != null -> put("id", anime.anilist)
                anime.mal != null -> put("idMal", anime.mal)
                else -> return emptyList()
            }
        }
        return listOfNotNull(api.queryOrNull(QUERY, variables)?.let(::parse))
    }

    internal companion object {
        const val QUERY = "query (\$id: Int, \$idMal: Int) { Media(id: \$id, idMal: \$idMal, type: ANIME) { id averageScore } }"

        /** `null` while AniList has no average yet. */
        fun parse(data: JsonObject): TitleRating? =
            TitleRating.of(RatingSource.ANILIST, data["Media"].obj?.get("averageScore").flexibleDouble, votes = null, TrackerService.ANILIST)
    }
}
