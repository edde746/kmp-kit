package com.edde746.trackers

import kotlinx.serialization.Serializable

/** Movie- or show-level ids that Trakt, Simkl and MDBList accept. */
@Serializable
data class ExternalIds(
    /** `tt0944947`. */
    val imdb: String? = null,
    val tmdb: Int? = null,
    val tvdb: Int? = null,
) {
    val isEmpty: Boolean get() = imdb == null && tmdb == null && tvdb == null

    /**
     * One id in a fixed preference order, as a stable name for the remote row.
     * One rather than all: which ids an item has varies with where the app got them, and a key that moved with them
     * would stop matching rows already queued.
     */
    fun rowIdentity(): String? = when {
        imdb != null -> "imdb=$imdb"
        tmdb != null -> "tmdb=$tmdb"
        tvdb != null -> "tvdb=$tvdb"
        else -> null
    }
}

/** Anime-list ids (MyAnimeList, AniList, Simkl, Kitsu, AniDB). */
@Serializable
data class AnimeIds(
    val mal: Int? = null,
    val anilist: Int? = null,
    val simkl: Int? = null,
    val kitsu: Int? = null,
    val anidb: Int? = null,
) {
    val isEmpty: Boolean get() = mal == null && anilist == null && simkl == null && kitsu == null && anidb == null
}

/** What was played or marked: a movie, or one episode. */
enum class TrackerMediaKind { MOVIE, EPISODE }

/** Which of a tracker account's content filters an item falls under: movie / series / anime. */
enum class TrackerContentType { MOVIE, SERIES, ANIME }

/**
 * The item a tracker write is about, built by the caller once per playback or mark from its own item ids and the
 * external ids it resolved for them. It is serializable, so a write stored for a later replay writes exactly this item.
 *
 * Numbers are in the numbering each kind of service uses: [season]/[episode] are the external ids' (IMDb/TVDB), which
 * can differ from the app's own (an anime catalog's season 1 episode 1 can be `tt5626028` S2E1); [animeEpisode] and
 * [animeProgress] are the anime list entry's.
 */
@Serializable
data class TrackerContext(
    /** The app's id of the title. Logged and keyed on, never sent. */
    val metaId: String,
    /** The app's id of what was played: the title's for a movie, the episode's otherwise. Never sent. */
    val videoId: String,
    val kind: TrackerMediaKind,
    /** Which of an account's content filters applies. */
    val contentType: TrackerContentType,
    val ids: ExternalIds = ExternalIds(),
    val anime: AnimeIds? = null,
    /** External numbering; set for [TrackerMediaKind.EPISODE] when the external ids know the episode. */
    val season: Int? = null,
    val episode: Int? = null,
    /** The episode's number on the anime list entry. */
    val animeEpisode: Int? = null,
    /**
     * The absolute progress a watched write claims on the anime list entry (episodes watched, this one included);
     * falls back to [animeEpisode]. Series-progress trackers write it; claims only move forward.
     */
    val animeProgress: Int? = null,
) {
    val isMovie: Boolean get() = kind == TrackerMediaKind.MOVIE
}

/** What a rating is about. Movies and shows rate everywhere; seasons and episodes where the service supports it. */
enum class RatingKind { MOVIE, SHOW, SEASON, EPISODE }

/** The target of a rating read or write; stored with a queued rating, so a replay rates exactly this. */
@Serializable
data class RatingTarget(
    val kind: RatingKind,
    val ids: ExternalIds = ExternalIds(),
    val anime: AnimeIds? = null,
    /** External numbering, for [RatingKind.SEASON] and [RatingKind.EPISODE]. */
    val season: Int? = null,
    val episode: Int? = null,
)
