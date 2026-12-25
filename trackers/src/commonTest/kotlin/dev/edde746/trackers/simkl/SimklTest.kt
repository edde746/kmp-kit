package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DeviceCodePoller
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.EpisodeHistory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.RealtimeScrobble
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.SendResult
import dev.edde746.trackers.ServiceChannel
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerMediaKind
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.catalog.TrackerWatchlist
import dev.edde746.trackers.catalog.WatchlistOutcome
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.client.Answer
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.Recorded
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.idKey
import dev.edde746.trackers.client.json
import dev.edde746.trackers.client.parse
import dev.edde746.trackers.ratings.RatingSource
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.ratings.TitleRating
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject

/**
 * Simkl against its documented answers (api.simkl.org):
 * - AUTH V2 device flow: https://api.simkl.org/api-reference/oauth2-device
 * - tokens and refresh: https://api.simkl.org/api-reference/oauth2-tokens, scopes: …/oauth2-scopes
 * - headers, and which calls carry the user's token: https://api.simkl.org/conventions/headers, …/api-reference/auth-v2
 * - scrobble: https://api.simkl.org/guides/scrobble
 * - history: https://api.simkl.org/api-reference/simkl/add-to-history; anime numbering: https://api.simkl.org/guides/anime
 * - ratings: https://api.simkl.org/api-reference/simkl/get-user-ratings, …/add-ratings
 * - plan to watch: https://api.simkl.org/api-reference/simkl/get-all-items
 * - ids: https://api.simkl.org/conventions/standard-media-objects
 * - title scores: https://api.simkl.org/api-reference/simkl/redirect, …/get-anime
 */
class SimklTest {
    private val now = 1_790_000_000L

    private fun provider(service: ScriptedService) =
        SimklProvider(service.http(TrackerService.SIMKL), "client-id", legacyClientId = null, APP, Duration.ZERO) { now }

    private val grant = DeviceCodeGrant("device-code-1", "BDWP-HQPK", "https://simkl.com/pin", null, 900, 5)

    private val episode = TrackerContext(
        metaId = "tt0944947",
        videoId = "tt0944947:1:2",
        kind = TrackerMediaKind.EPISODE,
        ids = ExternalIds(imdb = "tt0944947", tmdb = 1399),
        season = 1,
        episode = 2,
    )

    /** Attack on Titan S3E13 (TVDB), which Simkl files as episode 1 of its own "Season 3 part 2" entry (guides/anime). */
    private val animeEpisode = TrackerContext(
        metaId = "tmdb:1429",
        videoId = "tmdb:1429:3:13",
        kind = TrackerMediaKind.EPISODE,
        ids = ExternalIds(tmdb = 1429, tvdb = 267440),
        anime = AnimeIds(simkl = 931899),
        season = 3,
        episode = 13,
        animeEpisode = 1,
    )

    private val movie = TrackerContext(
        metaId = "tt1375666",
        videoId = "tt1375666",
        kind = TrackerMediaKind.MOVIE,
        ids = ExternalIds(imdb = "tt1375666"),
    )

    @Test
    fun theV2DeviceFlowAsksToWriteAndPollsUntilApproved() = runTest {
        val polls = ArrayDeque(listOf("authorization_pending", "slow_down", "ok"))
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/oauth2/device" -> json(
                    """{"device_code":"device-code-1","user_code":"BDWP-HQPK","verification_uri":"https://simkl.com/pin","verification_uri_complete":"https://simkl.com/pin?user_code=BDWP-HQPK","expires_in":900,"interval":5}""",
                )
                "/oauth2/token" -> when (val answer = polls.removeFirst()) {
                    "ok" -> json(
                        """{"access_token":"simkl_at_access1","token_type":"Bearer","expires_in":604800,"refresh_token":"simkl_rt_refresh1","scope":"media:read media:write"}""",
                    )
                    else -> json("""{"error":"$answer"}""", 400)
                }
                "/users/settings" -> json("""{"user":{"name":"Andrew","joined_at":"2014-01-01T00:00:00Z"},"account":{"id":1,"type":"free"}}""")
                else -> error("unexpected $request")
            }
        }
        val signIn = provider(service).signIn
        val requested = signIn.requestCode()
        assertEquals("https://simkl.com/pin?user_code=BDWP-HQPK", requested.verificationUrlComplete)
        assertEquals(mapOf("client_id" to "client-id", "scope" to "media:read media:write"), service.to("/oauth2/device").single().form())

        val result = DeviceCodePoller.poll(requested, testScheduler.timeSource) { signIn.probe(requested) }
        val session = signIn.session(assertIs<DevicePoll.Success>(result).token)

        assertEquals(TrackerSession("simkl_at_access1", "simkl_rt_refresh1", now + 604800, "Andrew", now), session)
        val poll = service.to("/oauth2/token").first().form()
        assertEquals("urn:ietf:params:oauth:grant-type:device_code", poll["grant_type"])
        assertEquals("device-code-1", poll["device_code"])
        val settings = service.to("/users/settings").single()
        assertEquals("Bearer simkl_at_access1", settings.headers["Authorization"])
        assertEquals("client-id", settings.headers["simkl-api-key"])
        assertEquals("test-app", settings.url.parameters["app-name"])
    }

    /** Simkl records no denial: a declined code answers `authorization_pending` until `expired_token`. */
    @Test
    fun anExpiredCodeEndsThePollingAndAV1ClientOrReadOnlyGrantFails() = runTest {
        assertEquals(DevicePoll.Expired, provider(ScriptedService(this) { json("""{"error":"expired_token"}""", 400) }).signIn.probe(grant))
        assertEquals(DevicePoll.Pending, provider(ScriptedService(this) { json("""{"error":"authorization_pending"}""", 400) }).signIn.probe(grant))
        val v1 = ScriptedService(this) {
            json("""{"error":"invalid_client","error_description":"This client_id is not enabled for OAuth 2.0"}""", 401)
        }
        assertFailsWith<TrackerException.SignIn> { provider(v1).signIn.probe(grant) }
        val readOnly = parse("""{"access_token":"simkl_at_a","expires_in":604800,"refresh_token":"simkl_rt_r","scope":"media:read"}""").jsonObject
        assertFailsWith<TrackerException.SignIn> { provider(ScriptedService(this) { error("no request") }).signIn.session(readOnly) }
    }

    @Test
    fun refreshingKeepsTheNonRotatingRefreshToken() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.form()["refresh_token"]) {
                "simkl_rt_refresh1" -> json("""{"access_token":"simkl_at_access2","token_type":"Bearer","expires_in":604800,"scope":"media:read media:write"}""")
                else -> json("""{"error":"invalid_grant"}""", 400)
            }
        }
        val old = TrackerSession("simkl_at_access1", "simkl_rt_refresh1", now, "Andrew", now - 604800)
        assertEquals(TrackerSession("simkl_at_access2", "simkl_rt_refresh1", now + 604800, "Andrew", now), provider(service).refresher.refresh(old))
        assertEquals("refresh_token", service.requests.first().form()["grant_type"])
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(service).refresher.refresh(old.copy(refreshToken = "simkl_rt_gone")) }.permanent)
    }

    @Test
    fun scrobblesCarryTwoDecimalsASeekSendsNothingAndAStopConflictIsDone() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/scrobble/stop") json("""{"watched_at":"2026-09-29T18:42:10Z","expires_at":"2026-09-29T19:42:10Z"}""", 409) else json("""{"id":1,"action":"start"}""", 201)
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        tracker.scrobble(episode, ScrobbleState.START, 42.4567)
        tracker.scrobble(episode, ScrobbleState.SEEK, 60.0)
        tracker.scrobble(episode, ScrobbleState.STOP, 95.0)

        assertEquals(listOf("/scrobble/start", "/scrobble/stop"), service.requests.map { it.path })
        assertEquals(
            parse("""{"progress":42.45,"show":{"ids":{"tmdb":1399,"imdb":"tt0944947"}},"episode":{"season":1,"number":2}}"""),
            parse(service.requests[0].body),
        )
        val start = service.requests[0]
        assertEquals("client-id", start.url.parameters["client_id"])
        assertEquals("test-app", start.url.parameters["app-name"])
        assertEquals("1", start.url.parameters["app-version"])
        assertEquals("client-id", start.headers["simkl-api-key"])
        assertEquals("Bearer access-1", start.headers["Authorization"])
        // A conflict on start is not documented as success.
        val conflicted = ScriptedService(this) { json("{}", 409) }
        assertIs<TrackerException.Api>(
            assertFailsWith<TrackerException> {
                (provider(conflicted).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble).scrobble(movie, ScrobbleState.START, 1.0)
            },
        )
    }

    /** guides/scrobble, "Changing the 80% threshold": the same value on every call. */
    @Test
    fun aStopIsJudgedByTheCallersThreshold() = runTest {
        val service = ScriptedService(this) { json("{}", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        tracker.scrobble(movie, ScrobbleState.START, 1.0, watchedPercent = 95)
        tracker.scrobble(movie, ScrobbleState.STOP, 85.0, watchedPercent = 95)
        assertEquals(listOf<String?>("95", "95"), service.requests.map { it.url.parameters["min_progress"] })
        tracker.reconcileWatchedAfterStop(movie, 70.0, watchedPercent = 70)
        assertEquals(0, service.to("/sync/history").size, "the stop recorded it")
        tracker.reconcileWatchedAfterStop(movie, 85.0, watchedPercent = 95)
        assertEquals(1, service.to("/sync/history").size)

        // Just short of the threshold stays short of it in the two decimals Simkl takes, so the stop records nothing.
        tracker.scrobble(movie, ScrobbleState.STOP, 89.999, watchedPercent = 90)
        assertEquals(parse("""{"progress":89.99,"movie":{"ids":{"imdb":"tt1375666"}}}"""), parse(service.requests.last().body))
        tracker.reconcileWatchedAfterStop(movie, 89.999, watchedPercent = 90)
        assertEquals(2, service.to("/sync/history").size)
    }

    @Test
    fun historyWritesTheEpisodeUnderItsShow() = runTest {
        val service = ScriptedService(this) { json("""{"added":{"movies":0,"shows":1,"episodes":1}}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        tracker.markWatched(episode)
        tracker.reconcileWatchedAfterStop(movie, 80.0)
        tracker.markUnwatched(movie)

        assertEquals(listOf("/sync/history", "/sync/history/remove"), service.requests.map { it.path })
        assertEquals(
            parse("""{"shows":[{"ids":{"tmdb":1399,"imdb":"tt0944947"},"use_tvdb_anime_seasons":true,"seasons":[{"number":1,"episodes":[{"number":2}]}]}]}"""),
            parse(service.requests[0].body),
        )
        assertEquals(parse("""{"movies":[{"ids":{"imdb":"tt1375666"}}]}"""), parse(service.requests[1].body))
    }

    /** A watch replayed late (queued offline or while rate limited) keeps when it happened; a removal has no date. */
    @Test
    fun aWatchCarriesItsDateAndARemovalNone() = runTest {
        val service = ScriptedService(this) { json("""{"added":{"movies":0,"shows":1,"episodes":1}}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as EpisodeHistory
        val at = Instant.parse("2026-09-28T20:00:00Z")
        tracker.writeHistory(listOf(HistoryItem(episode, at), HistoryItem(movie, at)), watched = true)
        tracker.writeHistory(listOf(HistoryItem(movie, at)), watched = false)

        assertEquals(
            parse(
                """{"movies":[{"ids":{"imdb":"tt1375666"},"watched_at":"2026-09-28T20:00:00Z"}],"shows":[{"ids":{"tmdb":1399,"imdb":"tt0944947"},""" +
                    """"use_tvdb_anime_seasons":true,"seasons":[{"number":1,"episodes":[{"number":2,"watched_at":"2026-09-28T20:00:00Z"}]}]}]}""",
            ),
            parse(service.to("/sync/history").single().body),
        )
        assertEquals(parse("""{"movies":[{"ids":{"imdb":"tt1375666"}}]}"""), parse(service.to("/sync/history/remove").single().body))
    }

    /** api.simkl.org/api-reference/simkl/add-to-history: 201 whatever resolved, the rest echoed under `not_found`. */
    @Test
    fun aHistoryWriteReturnsTheItemsSimklDoesntKnow() = runTest {
        val service = ScriptedService(this) {
            json(
                """{"added":{"movies":1,"shows":0,"episodes":1},"not_found":{"movies":[{"ids":{"imdb":"tt1375666"}}],""" +
                    """"shows":[{"ids":{"tmdb":1399,"imdb":"tt0944947"},"seasons":[{"number":1,"episodes":[{"number":2}]}]}]}}""",
                201,
            )
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as EpisodeHistory
        val known = HistoryItem(episode.copy(videoId = "tt0944947:1:3", episode = 3))
        val otherMovie = HistoryItem(movie.copy(metaId = "tt0133093", videoId = "tt0133093", ids = ExternalIds(imdb = "tt0133093")))

        val rejected = tracker.writeHistory(listOf(HistoryItem(episode), known, HistoryItem(movie), otherMovie), watched = true)

        assertEquals(listOf(episode.videoId, movie.videoId), rejected.map { it.context.videoId })
    }

    /**
     * An anime episode goes by its show's external ids in their own (TVDB) numbering, which Simkl maps onto its anime
     * entries; the mapping's Simkl id would pick one entry the numbers don't count in. An anime movie keeps it.
     */
    @Test
    fun anAnimeEpisodeGoesByItsShowsIdsAndAnAnimeMovieByItsSimklId() = runTest {
        val service = ScriptedService(this) { json("""{"id":1,"action":"start"}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        tracker.scrobble(animeEpisode, ScrobbleState.START, 0.0)
        tracker.markWatched(animeEpisode)
        val animeMovie = movie.copy(metaId = "tt0245429", videoId = "tt0245429", ids = ExternalIds(imdb = "tt0245429"), anime = AnimeIds(simkl = 37207))
        tracker.markWatched(animeMovie)

        assertEquals(
            parse("""{"progress":0.0,"show":{"ids":{"tvdb":267440,"tmdb":1429}},"episode":{"season":3,"number":13}}"""),
            parse(service.to("/scrobble/start").single().body),
        )
        val (episodeMark, movieMark) = service.to("/sync/history")
        assertEquals(
            parse("""{"shows":[{"ids":{"tvdb":267440,"tmdb":1429},"use_tvdb_anime_seasons":true,"seasons":[{"number":3,"episodes":[{"number":13}]}]}]}"""),
            parse(episodeMark.body),
        )
        assertEquals(parse("""{"movies":[{"ids":{"simkl":37207,"imdb":"tt0245429"}}]}"""), parse(movieMark.body))
    }

    /** guides/anime, path B: an entry without external ids or a season goes by the anime lists' ids and its own numbers. */
    @Test
    fun anAnimeEpisodeWithoutExternalIdsGoesByItsListEntry() = runTest {
        var answer = """{"id":1,"action":"start"}"""
        val service = ScriptedService(this) { json(answer, 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        val listed = TrackerContext("kitsu:51076", "kitsu:51076:4", TrackerMediaKind.EPISODE, anime = AnimeIds(mal = 62001, simkl = 3000001, kitsu = 51076), animeEpisode = 4)
        val ids = """{"simkl":3000001,"mal":62001,"kitsu":51076}"""
        tracker.scrobble(listed, ScrobbleState.START, 12.0)
        assertEquals(parse("""{"progress":12.0,"anime":{"ids":$ids},"episode":{"number":4}}"""), parse(service.requests.last().body))

        val fifth = listed.copy(videoId = "kitsu:51076:5", animeEpisode = 5)
        val history = tracker as EpisodeHistory
        // An external id without a season names no episode either.
        answer = """{"added":{"episodes":1},"not_found":{"movies":[],"shows":[{"ids":$ids,"episodes":[{"number":5}]}],"episodes":[]}}"""
        val rejected = history.writeHistory(listOf(HistoryItem(listed.copy(ids = ExternalIds(tmdb = 1))), HistoryItem(fifth)), watched = true)
        assertEquals(parse("""{"anime":[{"ids":$ids,"episodes":[{"number":4},{"number":5}]}]}"""), parse(service.requests.last().body))
        assertEquals(listOf(fifth.videoId), rejected.map { it.context.videoId })
        // A known entry comes back with only the episodes it lacks, under a season.
        answer = """{"deleted":{"episodes":1},"not_found":{"movies":[],"shows":[],"episodes":[{"ids":$ids,"seasons":[{"number":1,"episodes":[{"number":5}]}]}]}}"""
        val lacking = history.writeHistory(listOf(HistoryItem(listed), HistoryItem(fifth)), watched = false)
        assertEquals(listOf(fifth.videoId), lacking.map { it.context.videoId })
        tracker.markUnwatched(listed)
        assertEquals("/sync/history/remove", service.requests.last().path)
        assertEquals(parse("""{"anime":[{"ids":$ids,"episodes":[{"number":4}]}]}"""), parse(service.requests.last().body))
        assertEquals(listOf<String?>("simkl=3000001/4", "simkl=3000001/5"), listOf(listed, fifth).map(history::historyRowIdentity), "queued apart")
        assertEquals("simkl=3000001", history.historyRowIdentity(listed.copy(season = 1, episode = 4)), "the season and episode tell it apart, as in rows stored before")

        // A film known by the lists alone too.
        tracker.markWatched(TrackerContext("kitsu:1", "kitsu:1", TrackerMediaKind.MOVIE, anime = AnimeIds(mal = 7)))
        assertEquals(parse("""{"movies":[{"ids":{"mal":7}}]}"""), parse(service.requests.last().body))
    }

    /** add-to-history, `use_tmdb_seasons`: TMDB and TVDB split some shows' seasons differently. */
    @Test
    fun tmdbsNumbersAreSentAsTmdbs() = runTest {
        val service = ScriptedService(this) { json("""{"added":{"episodes":2}}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as EpisodeHistory
        val items = listOf(HistoryItem(episode.copy(tmdbNumbers = true)), HistoryItem(episode.copy(episode = 3)))
        tracker.writeHistory(items, watched = false)
        fun show(flag: String, number: Int) = """{"ids":{"tmdb":1399,"imdb":"tt0944947"},"$flag":true,"seasons":[{"number":1,"episodes":[{"number":$number}]}]}"""
        assertEquals(parse("""{"shows":[${show("use_tmdb_seasons", 2)},${show("use_tvdb_anime_seasons", 3)}]}"""), parse(service.requests.single().body))
    }

    @Test
    fun aRejectedTokenRefreshesAndEachLimitSignalSaysWhenToComeBack() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.headers["Authorization"] == "Bearer simkl_at_1") Answer(401) else json("{}", 201)
        }
        val credentials = FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1", refreshed = "simkl_at_2")
        provider(service).tracker(credentials).markWatched(movie)
        assertEquals(1, credentials.refreshes)
        assertEquals(2, service.requests.size)

        // api.simkl.org/resources/rate-limits, "Limit signals": the body tells them apart, and each wants its own wait.
        suspend fun refusal(answer: Answer): TrackerException =
            assertFailsWith<TrackerException> { provider(ScriptedService(this) { answer }).tracker(FakeCredentials(TrackerService.SIMKL)).markWatched(movie) }
        suspend fun waitFor(answer: Answer): Long? = assertIs<TrackerException.RateLimited>(refusal(answer)).retryAfterSeconds
        // The daily quota waits its Retry-After; the per-second rate about a second, whatever Retry-After (the daily reset's) says.
        assertEquals(45_000, waitFor(Answer(429, """{"error":"user_limit_exceeded"}""", mapOf("Retry-After" to "45000"))))
        assertEquals(2, waitFor(Answer(429, """{"error":"rate_limit"}""", mapOf("Retry-After" to "45000"))))
        // A throttling block from POST overages, and the per-user write lock.
        assertEquals(300, waitFor(Answer(412, """{"error":"client_id_failed"}""")))
        assertEquals(5, waitFor(Answer(400, """{"error":"RATE_LIMIT"}""")))
        // Any other 400 is an answer about the write.
        assertIs<TrackerException.Api>(refusal(Answer(400, """{"error":"bad_request"}""")))
    }

    /** A stop between the caller's threshold and Simkl's 80 % is two writes, which the service's channel spaces. */
    @Test
    fun writesGoASecondApartAsSimklsLimitAsks() = runTest {
        val sentAt = mutableListOf<Long>()
        val service = ScriptedService(this) {
            sentAt += testScheduler.currentTime
            json("{}", 201)
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as RealtimeScrobble
        val channel = ServiceChannel(backgroundScope, TrackerService.SIMKL)
        channel.submit(ScrobbleState.STOP, tracker.writeSpacing) {
            tracker.scrobble(movie, ScrobbleState.STOP, 75.0)
            SendResult.SENT
        }
        channel.submit(null, tracker.writeSpacing) {
            tracker.reconcileWatchedAfterStop(movie, 75.0)
            SendResult.SENT
        }.await()
        assertEquals(listOf("/scrobble/stop", "/sync/history"), service.requests.map { it.path })
        assertTrue(sentAt[1] - sentAt[0] >= 1_000, "${sentAt[1] - sentAt[0]} ms apart")
    }

    @Test
    fun ratingsMatchStringIdsAndOnlyWholeTitlesAreRated() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/sync/ratings/shows/1,2,3,4,5,6,7,8,9,10" -> json(
                    """{"shows":[{"user_rated_at":"2026-01-01T00:00:00Z","user_rating":8,"status":"watching","show":{"title":"Game of Thrones","year":2011,"ids":{"simkl":17465,"imdb":"tt0944947","tvdb":"121361"}}}]}""",
                )
                "/sync/ratings/anime/1,2,3,4,5,6,7,8,9,10" -> json("{}")
                else -> json("""{"added":{"shows":1}}""", 201)
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as Rating
        // tvdb comes back as a string; the local id is a number.
        assertEquals(8, tracker.rating(RatingTarget(RatingKind.SHOW, ExternalIds(tvdb = 121361))))
        tracker.rate(RatingTarget(RatingKind.SHOW, ExternalIds(imdb = "tt0944947")), 9)
        assertEquals(parse("""{"shows":[{"ids":{"imdb":"tt0944947"},"rating":9}]}"""), parse(service.to("/sync/ratings").single().body))
        assertFailsWith<TrackerException.Unsupported> { tracker.rate(RatingTarget(RatingKind.EPISODE, ExternalIds(imdb = "tt0944947"), season = 1, episode = 1), 9) }
    }

    /** Simkl files an anime film under `anime`, with a `show` node: a movie's score is there, and never a show's. */
    @Test
    fun anAnimeFilmsScoreIsAMoviesScore() = runTest {
        val service = ScriptedService(this) { request ->
            if ("/anime/" in request.path) {
                json("""{"anime":[{"user_rating":9,"anime_type":"movie","show":{"title":"Suzume","ids":{"simkl":3,"tmdb":"916224"}}}]}""")
            } else {
                json("{}")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as Rating
        assertEquals(9, tracker.rating(RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 916224))))
        assertEquals(null, tracker.rating(RatingTarget(RatingKind.SHOW, ExternalIds(tmdb = 916224))), "TMDB numbers shows and movies apart")
    }

    /** api.simkl.org/api-reference/simkl/get-activities, "Removal cascade": a title out of the library loses its rating. */
    @Test
    fun unwatchingAFilmLooksForItsRatingAgain() = runTest {
        var removed = false
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/sync/activities" -> json("""{"movies":{"rated_at":"2026-01-0${if (removed) 2 else 1}T00:00:00Z"},"anime":{"rated_at":null}}""")
                "/sync/ratings/movies/1,2,3,4,5,6,7,8,9,10" ->
                    json(if (removed) "{}" else """{"movies":[{"user_rating":8,"movie":{"ids":{"imdb":"tt1375666"}}}]}""")
                "/sync/history/remove" -> {
                    removed = true
                    json("""{"deleted":{"movies":1}}""")
                }
                else -> json("{}")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL))
        val target = RatingTarget(RatingKind.MOVIE, movie.ids)
        assertEquals(8, (tracker as Rating).rating(target))

        (tracker as EpisodeHistory).markUnwatched(movie)

        assertEquals(null, tracker.rating(target))
    }

    @Test
    fun aRatingOfATitleSimklDoesntKnowFails() = runTest {
        val service = ScriptedService(this) { json("""{"added":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[{"ids":{"imdb":"tt0000001"},"rating":9}]}}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.SIMKL)) as Rating
        assertFailsWith<TrackerException.Unsupported> { tracker.rate(RatingTarget(RatingKind.SHOW, ExternalIds(imdb = "tt0000001")), 9) }
    }

    @Test
    fun planToWatchIsARowOfFilmsAndOneOfSeriesWithAnimeInBoth() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/sync/all-items/shows/plantowatch" -> json(
                    """{"shows":[{"added_to_watchlist_at":"2026-01-01T00:00:00Z","status":"plantowatch","show":{"title":"Severance","year":2022,"poster":"16/1616a","ids":{"simkl":1,"imdb":"tt11280740","tmdb":"95396"}}}]}""",
                )
                "/sync/all-items/anime/plantowatch" -> json(
                    """{"anime":[{"status":"plantowatch","anime_type":"tv","show":{"title":"Frieren","year":2023,"ids":{"simkl":2,"mal":"52991","anidb":"17617"}}},{"status":"plantowatch","anime_type":"movie","show":{"title":"Suzume","year":2022,"ids":{"simkl":3,"tmdb":"916224"}}}]}""",
                )
                "/sync/all-items/movies/plantowatch" -> json(
                    """{"movies":[{"status":"plantowatch","movie":{"title":"Obscure","ids":{"simkl":4}}},{"status":"plantowatch","movie":{"title":"TVDB's","ids":{"simkl":5,"tvdb":"77"}}}]}""",
                )
                else -> error("unexpected $request")
            }
        }
        val catalog = provider(service).catalog(FakeCredentials(TrackerService.SIMKL))
        val series = catalog.catalogs().single { it.id == "plantowatch.series" }
        val page = catalog.page(series)
        assertEquals(listOf("tt11280740" to CatalogType.SERIES, "mal:52991" to CatalogType.SERIES), page.items.map { it.idKey to it.type })
        assertEquals("https://simkl.in/posters/16/1616a_m.webp", page.items[0].poster)
        assertEquals(null, page.next)

        val films = catalog.page(catalog.catalogs().single { it.id == "plantowatch.movie" }).items
        assertEquals(listOf("Obscure", "TVDB's", "Suzume"), films.map { it.name }, "one Simkl names by its own id alone is still a row item")
        assertEquals(listOf(4, 5, 3), films.map { it.anime?.simkl })
        assertEquals(77, films[1].ids.tvdb)
        assertTrue(films.all { it.type == CatalogType.MOVIE })
    }

    /** Adding would move an entry off the list it is on: one with something watched stays there. */
    @Test
    fun addingPlansATitleWithoutTouchingWhatWasWatched() = runTest {
        suspend fun added(watched: String, outcome: WatchlistOutcome): List<Recorded> {
            val service = ScriptedService(this) { request ->
                when (request.path) {
                    "/sync/watched" -> json("[$watched]")
                    "/sync/add-to-list" -> json("""{"added":{"shows":1}}""", 201)
                    else -> error("unexpected $request")
                }
            }
            val watchlist = provider(service).catalog(FakeCredentials(TrackerService.SIMKL)) as TrackerWatchlist
            assertEquals(outcome, watchlist.addToWatchlist(WatchlistTarget(isMovie = false, ids = ExternalIds(imdb = "tt11280740"))), watched)
            assertEquals(parse("""[{"type":"show","ids":{"imdb":"tt11280740"}}]"""), parse(service.to("/sync/watched").single().body))
            return service.to("/sync/add-to-list")
        }
        val fresh = listOf(
            """{"result":false,"simkl":1,"list":null,"last_watched_at":null}""",
            """{"result":true,"simkl":1,"list":"dropped","last_watched_at":null,"episodes_watched":0}""",
        )
        for (item in fresh) assertEquals(parse("""{"shows":[{"to":"plantowatch","ids":{"imdb":"tt11280740"}}]}"""), parse(added(item, WatchlistOutcome.DONE).single().body), item)
        val kept = listOf(
            """{"result":true,"simkl":1,"list":"plantowatch","last_watched_at":null,"episodes_watched":0}""",
            """{"result":true,"simkl":1,"list":"completed","last_watched_at":null}""",
            """{"result":true,"simkl":1,"list":"watching","last_watched_at":"2026-01-01T00:00:00Z","episodes_watched":3}""",
            """{"result":true,"simkl":1,"list":"hold","last_watched_at":null,"episodes_watched":3}""",
        )
        for (item in kept) {
            assertEquals(0, added(item, if ("plantowatch" in item) WatchlistOutcome.DONE else WatchlistOutcome.KEPT_PROGRESS).size, item)
        }
    }

    /** Removing drops the library entry, its history and score included: only while it is planned and has neither. */
    @Test
    fun removingDropsOnlyAPlannedEntryWithNothingRecorded() = runTest {
        suspend fun removed(target: WatchlistTarget, entry: String, outcome: WatchlistOutcome = WatchlistOutcome.DONE): List<Recorded> {
            val service = ScriptedService(this) { request ->
                when (request.path) {
                    "/sync/history/remove" -> json("{}", 201)
                    "/sync/all-items/shows/plantowatch" -> json("""{"shows":[$entry]}""")
                    "/sync/all-items/movies/plantowatch" -> json("""{"movies":[]}""")
                    "/sync/all-items/anime/plantowatch" ->
                        json("""{"anime":[{"anime_type":"movie","last_watched_at":null,"user_rating":null,"show":{"ids":{"simkl":3,"tmdb":"916224"}}}]}""")
                    else -> error("unexpected $request")
                }
            }
            assertEquals(outcome, (provider(service).catalog(FakeCredentials(TrackerService.SIMKL)) as TrackerWatchlist).removeFromWatchlist(target), entry)
            return service.to("/sync/history/remove")
        }
        fun entry(recorded: String) = """{"status":"plantowatch",$recorded,"show":{"title":"Severance","ids":{"simkl":1,"imdb":"tt11280740"}}}"""
        val severance = WatchlistTarget(isMovie = false, ids = ExternalIds(imdb = "tt11280740", tmdb = 95396))
        val untouched = entry(""""last_watched_at":null,"user_rating":null,"watched_episodes_count":0""")
        assertEquals(parse("""{"shows":[{"ids":{"simkl":1}}]}"""), parse(removed(severance, untouched).single().body), "the entry that was checked")
        assertEquals(0, removed(WatchlistTarget(isMovie = false, ids = ExternalIds(imdb = "tt0944947")), untouched).size)
        assertEquals(0, removed(severance, entry(""""user_rating":8"""), WatchlistOutcome.KEPT_SCORE).size)
        for (recorded in listOf(""""watched_episodes_count":2""", """"last_watched_at":"2026-01-01T00:00:00Z"""")) {
            assertEquals(0, removed(severance, entry(recorded), WatchlistOutcome.KEPT_PROGRESS).size, recorded)
        }
        // Two planned seasons of one anime, which share its TVDB id: the one whose Simkl id is known goes.
        val seasons = listOf(439744, 931899).joinToString { """{"status":"plantowatch","last_watched_at":null,"user_rating":null,"show":{"ids":{"simkl":$it,"tvdb":"267440"}}}""" }
        val second = WatchlistTarget(isMovie = false, ids = ExternalIds(tvdb = 267440), anime = AnimeIds(simkl = 931899))
        assertEquals(parse("""{"shows":[{"ids":{"simkl":931899}}]}"""), parse(removed(second, seasons).single().body))
        // An anime film, which Simkl lists under `anime`.
        assertEquals(1, removed(WatchlistTarget(isMovie = true, ids = ExternalIds(tmdb = 916224)), untouched).size)
        assertEquals(0, removed(WatchlistTarget(isMovie = false, ids = ExternalIds(tmdb = 916224)), untouched).size)
    }

    @Test
    fun planToWatchAsksNothingMoreAboutATitleSimklDoesntKnow() = runTest {
        val service = ScriptedService(this) { json("""[{"result":"not_found"}]""") }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.SIMKL)) as TrackerWatchlist
        assertFailsWith<TrackerException.Unsupported> { watchlist.addToWatchlist(WatchlistTarget(isMovie = true, ids = ExternalIds(tmdb = 999999))) }
        assertEquals(1, service.requests.size)
    }

    /** api.simkl.org/api-reference/simkl/add-to-list: an id Simkl can't resolve is answered 201 under `not_found`. */
    @Test
    fun planToWatchFailsForATitleSimklDoesntKnow() = runTest {
        val service = ScriptedService(this) { json("""{"added":{"movies":[],"shows":[]},"not_found":{"movies":[],"shows":[{"to":"plantowatch","ids":{"tmdb":999999}}]}}""", 201) }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.SIMKL)) as TrackerWatchlist
        assertFailsWith<TrackerException.Unsupported> { watchlist.addToWatchlist(WatchlistTarget(isMovie = false, ids = ExternalIds(tmdb = 999999))) }
    }

    /**
     * Title scores: `/redirect` carries the account's token (a V2 client gets 401 `user_token_required` without one;
     * a rejected token refreshes once) and isn't followed; the detail record goes without the token, so Simkl's edge
     * cache answers it.
     */
    @Test
    fun titleScoresResolveWithTheTokenAndReadTheCachedRecordWithout() = runTest {
        val service = ScriptedService(this) { request ->
            when {
                request.path == "/redirect" && request.headers["Authorization"] == "Bearer simkl_at_1" ->
                    json("""{"error":"user_token_failed","code":401}""", 401)
                request.path == "/redirect" -> Answer(301, headers = mapOf("Location" to "https://simkl.com/movies/53536/the-shawshank-redemption"))
                request.path == "/movies/53536" -> json("""{"title":"The Shawshank Redemption","ids":{"simkl":53536},"ratings":{"simkl":{"rating":8.9,"votes":13542},"imdb":{"rating":9.3,"votes":3207270}}}""")
                else -> error("unexpected $request")
            }
        }
        val credentials = FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1", refreshed = "simkl_at_2")
        val scores = provider(service).ratings(credentials).ratings(RatingTitle(movie = true, ids = ExternalIds(imdb = "tt0111161", tmdb = 278)))

        val s = TrackerService.SIMKL
        assertEquals(listOf(TitleRating(RatingSource.SIMKL, 8.9, 13542, s), TitleRating(RatingSource.IMDB, 9.3, 3207270, s)), scores)
        assertEquals(listOf("/redirect", "/redirect", "/movies/53536"), service.requests.map { it.path })
        assertEquals(1, credentials.refreshes)
        val redirect = service.requests[1]
        assertEquals("Bearer simkl_at_2", redirect.headers["Authorization"])
        assertEquals(listOf("simkl", "tt0111161", "278", "movie"), listOf("to", "imdb", "tmdb", "type").map { redirect.url.parameters[it] })
        val record = service.requests[2]
        assertEquals(null, record.headers["Authorization"])
        assertEquals("client-id", record.url.parameters["client_id"])
        assertEquals("test-app", record.url.parameters["app-name"])
    }

    private companion object {
        val APP = TrackerApp("test-app", "1")
    }
}
