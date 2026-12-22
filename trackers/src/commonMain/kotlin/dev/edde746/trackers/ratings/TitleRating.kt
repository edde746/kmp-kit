package dev.edde746.trackers.ratings

import dev.edde746.trackers.TrackerService

/**
 * Where a title's score comes from, in display order: critics, audiences, then the trackers.
 *
 * @param key a stable name, for ids, logs and storage.
 * @param scale the top of the source's own scale, the one [TitleRating.value] is on.
 * @param service the tracker whose own score this is, when one is: its answer is the authority on that score.
 */
public enum class RatingSource(public val key: String, public val scale: Double, public val service: TrackerService? = null) {
    /** The Tomatometer, 0–100 %. */
    ROTTEN_TOMATOES_CRITICS("rt_critics", 100.0),

    /** The Popcornmeter, 0–100 %. */
    ROTTEN_TOMATOES_AUDIENCE("rt_audience", 100.0),
    IMDB("imdb", 10.0),

    /** TMDB's user score, 0–100 %. */
    TMDB("tmdb", 100.0),

    /** The Metascore, 0–100. */
    METACRITIC("metacritic", 100.0),

    /** 0–5 stars. */
    LETTERBOXD("letterboxd", 5.0),

    /** Trakt's community rating as Trakt shows it, 0–100 %. */
    TRAKT("trakt", 100.0, TrackerService.TRAKT),
    SIMKL("simkl", 10.0, TrackerService.SIMKL),

    /** MyAnimeList's mean score. */
    MYANIMELIST("mal", 10.0, TrackerService.MYANIMELIST),

    /** AniList's average score, 0–100 %. */
    ANILIST("anilist", 100.0, TrackerService.ANILIST);

    override fun toString(): String = key

    public companion object {
        /** `null` for a key this version doesn't know. */
        public fun fromKey(key: String): RatingSource? = entries.firstOrNull { it.key == key }
    }
}

/**
 * A title's score from one [source], on that source's own scale ([RatingSource.scale]).
 *
 * @param votes how many ratings or reviews it rests on, where the answer says.
 * @param origin the tracker that answered it; `null` when it came from elsewhere.
 */
public data class TitleRating(
    public val source: RatingSource,
    public val value: Double,
    public val votes: Long? = null,
    public val origin: TrackerService? = null,
) {
    public companion object {
        /**
         * A score as a service or another source reported it, or `null` when it is no score: missing, outside the
         * source's scale, zero (services write 0 for "not rated yet") or resting on no votes.
         */
        public fun of(source: RatingSource, value: Double?, votes: Long?, origin: TrackerService?): TitleRating? {
            if (value == null || value.isNaN() || value <= 0.0 || value > source.scale) return null
            if (votes != null && votes <= 0L) return null
            return TitleRating(source, value, votes, origin)
        }
    }
}
