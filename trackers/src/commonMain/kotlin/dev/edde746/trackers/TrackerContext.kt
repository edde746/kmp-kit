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
public class ExternalIds(
    public val imdb: String? = null,
    public val tmdb: Int? = null,
    public val tvdb: Int? = null,
) {
    public val isEmpty: Boolean get() = imdbId == null && tmdb == null && tvdb == null

    public fun copy(imdb: String? = this.imdb, tmdb: Int? = this.tmdb, tvdb: Int? = this.tvdb): ExternalIds = ExternalIds(imdb, tmdb, tvdb)

    override fun equals(other: Any?): Boolean = other is ExternalIds && imdb == other.imdb && tmdb == other.tmdb && tvdb == other.tvdb

    override fun hashCode(): Int = (imdb.hashCode() * 31 + tmdb.hashCode()) * 31 + tvdb.hashCode()

    override fun toString(): String = "ExternalIds(imdb=$imdb, tmdb=$tmdb, tvdb=$tvdb)"
}

/** Anime-list ids (MyAnimeList, AniList, Simkl, Kitsu, AniDB). */
@Serializable
public class AnimeIds(
    public val mal: Int? = null,
    public val anilist: Int? = null,
    public val simkl: Int? = null,
    public val kitsu: Int? = null,
    public val anidb: Int? = null,
) {
    public val isEmpty: Boolean get() = mal == null && anilist == null && simkl == null && kitsu == null && anidb == null

    public fun copy(
        mal: Int? = this.mal,
        anilist: Int? = this.anilist,
        simkl: Int? = this.simkl,
        kitsu: Int? = this.kitsu,
        anidb: Int? = this.anidb,
    ): AnimeIds = AnimeIds(mal, anilist, simkl, kitsu, anidb)

    override fun equals(other: Any?): Boolean = other is AnimeIds && mal == other.mal && anilist == other.anilist &&
        simkl == other.simkl && kitsu == other.kitsu && anidb == other.anidb

    override fun hashCode(): Int = (((mal.hashCode() * 31 + anilist.hashCode()) * 31 + simkl.hashCode()) * 31 + kitsu.hashCode()) * 31 + anidb.hashCode()

    override fun toString(): String = "AnimeIds(mal=$mal, anilist=$anilist, simkl=$simkl, kitsu=$kitsu, anidb=$anidb)"
}

/** What was played or marked: a movie, or one episode. */
public enum class TrackerMediaKind { MOVIE, EPISODE }

/**
 * The item a tracker write is about, built by the caller once per playback or mark from its own item ids and the
 * external ids it resolved for them. It is serializable, so a write stored for a later replay writes exactly this item.
 *
 * Numbers are in the numbering each kind of service uses: [season]/[episode] are the external ids' (IMDb/TVDB), which
 * can differ from the app's own (an anime catalog's season 1 episode 1 can be `tt5626028` S2E1); [animeEpisode] and
 * [animeProgress] are the anime list entry's.
 *
 * @param metaId the app's id of the title. Logged, never sent.
 * @param videoId the app's id of what was played: the title's for a movie, the episode's otherwise. Logged, never sent.
 * @param season external numbering; set for [TrackerMediaKind.EPISODE] when the external ids know the episode.
 * @param animeEpisode the episode's number on the anime list entry.
 * @param animeProgress the absolute progress a watched write claims on the anime list entry (episodes watched, this one
 *   included); falls back to [animeEpisode]. Series-progress trackers write it; claims only move forward.
 */
@Serializable
public class TrackerContext(
    public val metaId: String,
    public val videoId: String,
    public val kind: TrackerMediaKind,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val season: Int? = null,
    public val episode: Int? = null,
    public val animeEpisode: Int? = null,
    public val animeProgress: Int? = null,
) {
    public val isMovie: Boolean get() = kind == TrackerMediaKind.MOVIE

    public fun copy(
        metaId: String = this.metaId,
        videoId: String = this.videoId,
        kind: TrackerMediaKind = this.kind,
        ids: ExternalIds = this.ids,
        anime: AnimeIds? = this.anime,
        season: Int? = this.season,
        episode: Int? = this.episode,
        animeEpisode: Int? = this.animeEpisode,
        animeProgress: Int? = this.animeProgress,
    ): TrackerContext = TrackerContext(metaId, videoId, kind, ids, anime, season, episode, animeEpisode, animeProgress)

    override fun equals(other: Any?): Boolean = other is TrackerContext && metaId == other.metaId && videoId == other.videoId &&
        kind == other.kind && ids == other.ids && anime == other.anime && season == other.season && episode == other.episode &&
        animeEpisode == other.animeEpisode && animeProgress == other.animeProgress

    override fun hashCode(): Int = (videoId.hashCode() * 31 + ids.hashCode()) * 31 + episode.hashCode()

    override fun toString(): String =
        "TrackerContext(metaId=$metaId, videoId=$videoId, kind=$kind, ids=$ids, anime=$anime, season=$season, episode=$episode, " +
            "animeEpisode=$animeEpisode, animeProgress=$animeProgress)"
}

/** What a rating is about. Movies and shows rate everywhere; seasons and episodes where the service supports it. */
public enum class RatingKind { MOVIE, SHOW, SEASON, EPISODE }

/**
 * The target of a rating read or write; stored with a queued rating, so a replay rates exactly this.
 *
 * @param season external numbering, for [RatingKind.SEASON] and [RatingKind.EPISODE]; [episode] as well.
 */
@Serializable
public class RatingTarget(
    public val kind: RatingKind,
    public val ids: ExternalIds = ExternalIds(),
    public val anime: AnimeIds? = null,
    public val season: Int? = null,
    public val episode: Int? = null,
) {
    public fun copy(
        kind: RatingKind = this.kind,
        ids: ExternalIds = this.ids,
        anime: AnimeIds? = this.anime,
        season: Int? = this.season,
        episode: Int? = this.episode,
    ): RatingTarget = RatingTarget(kind, ids, anime, season, episode)

    override fun equals(other: Any?): Boolean = other is RatingTarget && kind == other.kind && ids == other.ids &&
        anime == other.anime && season == other.season && episode == other.episode

    override fun hashCode(): Int = ((kind.hashCode() * 31 + ids.hashCode()) * 31 + season.hashCode()) * 31 + episode.hashCode()

    override fun toString(): String = "RatingTarget(kind=$kind, ids=$ids, anime=$anime, season=$season, episode=$episode)"
}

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
