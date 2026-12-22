package dev.edde746.trackers

import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.ratings.RatingSource
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the apps keep in their stores and queues, as 0.4.0 wrote it: a later version reads it and writes the same. */
class StoredFormsTest {
    private fun <T> check(serializer: KSerializer<T>, value: T, stored: String) {
        assertEquals(value, Json.decodeFromString(serializer, stored))
        assertEquals(stored, Json.encodeToString(serializer, value))
    }

    @Test
    fun aSession() {
        check(
            TrackerSession.serializer(),
            TrackerSession("access-1", "refresh-1", 1_790_604_800, "carol", 1_790_000_000),
            """{"accessToken":"access-1","refreshToken":"refresh-1","expiresAt":1790604800,"username":"carol","createdAt":1790000000}""",
        )
        check(TrackerSession.serializer(), TrackerSession("access-1", createdAt = 1), """{"accessToken":"access-1","createdAt":1}""")
    }

    @Test
    fun aQueuedWritesItem() {
        check(
            TrackerContext.serializer(),
            TrackerContext(
                "m", "v", TrackerMediaKind.EPISODE, ExternalIds("tt0944947", 1399, 121361), AnimeIds(1, 2, 3, 4, 5),
                season = 1, episode = 2, animeEpisode = 3, animeProgress = 4,
            ),
            """{"metaId":"m","videoId":"v","kind":"EPISODE","ids":{"imdb":"tt0944947","tmdb":1399,"tvdb":121361},""" +
                """"anime":{"mal":1,"anilist":2,"simkl":3,"kitsu":4,"anidb":5},"season":1,"episode":2,"animeEpisode":3,"animeProgress":4}""",
        )
        check(TrackerContext.serializer(), TrackerContext("m", "m", TrackerMediaKind.MOVIE), """{"metaId":"m","videoId":"m","kind":"MOVIE"}""")
    }

    @Test
    fun aQueuedRatingsAndWatchlistsTarget() {
        check(
            RatingTarget.serializer(),
            RatingTarget(RatingKind.EPISODE, ExternalIds(imdb = "tt0944947"), AnimeIds(mal = 1), season = 1, episode = 2),
            """{"kind":"EPISODE","ids":{"imdb":"tt0944947"},"anime":{"mal":1},"season":1,"episode":2}""",
        )
        for (kind in listOf("MOVIE", "SHOW", "SEASON")) check(RatingTarget.serializer(), RatingTarget(RatingKind.valueOf(kind)), """{"kind":"$kind"}""")
        check(
            WatchlistTarget.serializer(),
            WatchlistTarget(isMovie = true, ExternalIds(tmdb = 278), AnimeIds(simkl = 3)),
            """{"isMovie":true,"ids":{"tmdb":278},"anime":{"simkl":3}}""",
        )
    }

    @Test
    fun theNamesOfServicesRowsAndSources() {
        assertEquals(listOf("trakt", "simkl", "mdblist", "mal", "anilist"), TrackerService.entries.map { it.id })
        for (service in TrackerService.entries) assertEquals(service, TrackerService.fromId(service.id))
        val kinds = listOf("WATCHLIST", "RECOMMENDED", "TRENDING", "PLAN_TO_WATCH", "PLANNING", "AIRING", "LIST", "PUBLIC_LIST")
        assertEquals<List<String?>>(kinds, kinds.map { TrackerCatalog.Kind.fromName(it)?.name })
        val sources = listOf("rt_critics", "rt_audience", "imdb", "tmdb", "metacritic", "letterboxd", "trakt", "simkl", "mal", "anilist")
        assertEquals<List<String?>>(sources, sources.map { RatingSource.fromKey(it)?.key })
        assertNull(TrackerService.fromId("plex"))
        assertNull(TrackerCatalog.Kind.fromName("NEXT"))
        assertNull(RatingSource.fromKey("next"))
    }
}
