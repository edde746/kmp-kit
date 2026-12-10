package dev.edde746.trackers.ratings

import dev.edde746.trackers.TrackerService

/**
 * Where a title's score comes from. A later version may add sources (MDBList reports more over time): [entries] grows,
 * and a `when` over sources needs an `else` branch.
 *
 * @param key a stable name, for ids, logs and storage.
 * @param scale the top of the source's own scale, the one [TitleRating.value] is on.
 * @param service the tracker whose own score this is, when one is: its answer is the authority on that score.
 */
public class RatingSource private constructor(public val key: String, public val scale: Double, public val service: TrackerService? = null) {
    override fun toString(): String = key

    public companion object {
        /** The Tomatometer, 0–100 %. */
        public val ROTTEN_TOMATOES_CRITICS: RatingSource = RatingSource("rt_critics", 100.0)

        /** The Popcornmeter, 0–100 %. */
        public val ROTTEN_TOMATOES_AUDIENCE: RatingSource = RatingSource("rt_audience", 100.0)
        public val IMDB: RatingSource = RatingSource("imdb", 10.0)

        /** TMDB's user score, 0–100 %. */
        public val TMDB: RatingSource = RatingSource("tmdb", 100.0)

        /** The Metascore, 0–100. */
        public val METACRITIC: RatingSource = RatingSource("metacritic", 100.0)

        /** 0–5 stars. */
        public val LETTERBOXD: RatingSource = RatingSource("letterboxd", 5.0)

        /** Trakt's community rating as Trakt shows it, 0–100 %. */
        public val TRAKT: RatingSource = RatingSource("trakt", 100.0, TrackerService.TRAKT)
        public val SIMKL: RatingSource = RatingSource("simkl", 10.0, TrackerService.SIMKL)

        /** MyAnimeList's mean score. */
        public val MYANIMELIST: RatingSource = RatingSource("mal", 10.0, TrackerService.MYANIMELIST)

        /** AniList's average score, 0–100 %. */
        public val ANILIST: RatingSource = RatingSource("anilist", 100.0, TrackerService.ANILIST)

        /** Every source this version knows, in display order: critics, audiences, then the trackers. */
        public val entries: List<RatingSource> = listOf(
            ROTTEN_TOMATOES_CRITICS, ROTTEN_TOMATOES_AUDIENCE, IMDB, TMDB, METACRITIC, LETTERBOXD, TRAKT, SIMKL, MYANIMELIST, ANILIST,
        )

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
public class TitleRating(public val source: RatingSource, public val value: Double, public val votes: Long? = null, public val origin: TrackerService? = null) {
    override fun equals(other: Any?): Boolean = other is TitleRating && source == other.source && value == other.value &&
        votes == other.votes && origin == other.origin

    override fun hashCode(): Int = (source.hashCode() * 31 + value.hashCode()) * 31 + votes.hashCode()

    override fun toString(): String = "TitleRating(source=$source, value=$value, votes=$votes, origin=$origin)"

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
