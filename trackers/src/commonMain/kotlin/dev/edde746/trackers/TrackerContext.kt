package dev.edde746.trackers

import dev.edde746.trackers.client.imdbId
import kotlinx.serialization.Serializable

/**
 * Movie- or show-level ids that Trakt, Simkl and MDBList accept. An [imdb] that isn't an IMDb title id (`tt` and 1 to
 * 10 digits) counts as none: no request carries it.
 *
 * @param imdb an IMDb title id, `tt0944947`.
 */
@Serializable
public data class ExternalIds(
    public val imdb: String? = null,
    public val tmdb: Int? = null,
    public val tvdb: Int? = null,
) {
    public val isEmpty: Boolean get() = imdbId == null && tmdb == null && tvdb == null
}

/** Anime-list ids (MyAnimeList, AniList, Simkl, Kitsu, AniDB). */
@Serializable
public data class AnimeIds(
    public val mal: Int? = null,
    public val anilist: Int? = null,
    public val simkl: Int? = null,
    public val kitsu: Int? = null,
    public val anidb: Int? = null,
) {
    public val isEmpty: Boolean get() = mal == null && anilist == null && simkl == null && kitsu == null && anidb == null
}

/** What was played or marked: a movie, or one episode. */
public enum class TrackerMediaKind { MOVIE, EPISODE }

/**
 * The item a tracker write is about, built by the caller once per playback or mark from its own item ids and the
 * external ids it resolved for them. It is serializable, so a write stored for a later replay writes exactly this item.
 *
 * Numbers are in the numbering each kind of service uses: [season]/[episode] are the external ids' (IMDb/TVDB, or
 * TMDB with [tmdbNumbers]), which can differ from the app's own (an anime catalog's season 1 episode 1 can be
 * `tt5626028` S2E1); [animeEpisode] and [animeProgress] are the anime list entry's.
 *
 * @param metaId the app's id of the title. Logged, never sent.
 * @param videoId the app's id of what was played: the title's for a movie, the episode's otherwise. Logged, never sent.
 * @param season external numbering; set for [TrackerMediaKind.EPISODE] when the external ids know the episode.
 * @param animeEpisode the episode's number on the anime list entry.
 * @param animeProgress the absolute progress a watched write claims on the anime list entry (episodes watched, this one
 *   included); falls back to [animeEpisode]. Series-progress trackers write it; claims only move forward.
 * @param tmdbNumbers [season] and [episode] are TMDB's, whatever ids the item has: TMDB splits some shows into other
 *   seasons than TVDB and IMDb. Simkl is told.
 * @param episodeIds the episode's own ids, not its show's ([ids]), where the caller has them. History marks and removals
 *   go by them instead of the numbers, which only mean the same episode where both sides split the show alike.
 */
@Serializable
public data class TrackerContext(
    public val metaId: String,
    public val videoId: String,
    public val kind: TrackerMediaKind,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val season: Int? = null,
    public val episode: Int? = null,
    public val animeEpisode: Int? = null,
    public val animeProgress: Int? = null,
    public val tmdbNumbers: Boolean = false,
    public val episodeIds: ExternalIds? = null,
) {
    public val isMovie: Boolean get() = kind == TrackerMediaKind.MOVIE
}

/** What a rating is about. Movies and shows rate everywhere; seasons and episodes where the service supports it. */
public enum class RatingKind { MOVIE, SHOW, SEASON, EPISODE }

/**
 * The target of a rating read or write; stored with a queued rating, so a replay rates exactly this.
 *
 * @param season external numbering, for [RatingKind.SEASON] and [RatingKind.EPISODE]; [episode] as well.
 */
@Serializable
public data class RatingTarget(
    public val kind: RatingKind,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val season: Int? = null,
    public val episode: Int? = null,
)

/**
 * One of [ids] in a fixed preference order (IMDb, TMDB, TVDB) as a name for a remote row, `null` without any: the
 * service-side identity [EpisodeHistory.historyRowIdentity] builds on.
 */
internal fun ExternalIds.rowIdentity(): String? = when {
    imdbId != null -> "imdb=$imdbId"
    tmdb != null -> "tmdb=$tmdb"
    tvdb != null -> "tvdb=$tvdb"
    else -> null
}
