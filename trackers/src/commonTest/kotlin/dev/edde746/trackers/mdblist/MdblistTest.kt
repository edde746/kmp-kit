package dev.edde746.trackers.mdblist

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
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerMediaKind
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerWatchlist
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.client.Answer
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.idKey
import dev.edde746.trackers.client.json
import dev.edde746.trackers.client.parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * MDBList against its documented answers:
 * - device code, refresh and revoke: https://api.mdblist.com/docs/authentication/
 * - scrobble, `/sync/watched`, `/sync/ratings`, `/user`, `/lists/user`, list items: the OpenAPI schema behind
 *   https://api.mdblist.com/docs/ (`/schema/`), including its 429 + `Retry-After` rate-limit rule
 */
class MdblistTest {
    private val now = 1_790_000_000L

    private fun provider(service: ScriptedService) = MdblistProvider(service.http(TrackerService.MDBLIST), "client-id", TrackerApp("test-app", "1")) { now }

    private val grant = DeviceCodeGrant("device-code-1", "ABCD-EFGH", "https://mdblist.com/oauth/device/", null, 300, 5)

    private val movie = TrackerContext(
        metaId = "tt0111161",
        videoId = "tt0111161",
        kind = TrackerMediaKind.MOVIE,
        ids = ExternalIds(imdb = "tt0111161", tmdb = 278, tvdb = 1),
    )

    private val episode = TrackerContext(
        metaId = "tmdb:1396",
        videoId = "tmdb:1396:1:2",
        kind = TrackerMediaKind.EPISODE,
        ids = ExternalIds(tmdb = 1396),
        season = 1,
        episode = 2,
    )

    @Test
    fun theDeviceFlowPrefillsTheCodeAndPollsUntilApproved() = runTest {
        val polls = ArrayDeque(listOf("authorization_pending", "slow_down", "ok"))
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/oauth/device-authorization/" -> json(
                    """{"device_code":"device-code-1","user_code":"ABCD-EFGH","verification_uri":"https://mdblist.com/oauth/device/","expires_in":300,"interval":5}""",
                )
                "/oauth/token/" -> when (val answer = polls.removeFirst()) {
                    "ok" -> json("""{"access_token":"access-1","token_type":"Bearer","expires_in":2592000,"refresh_token":"refresh-1","scope":"write"}""")
                    else -> json("""{"error":"$answer"}""", 400)
                }
                "/user" -> json("""{"user_id":1,"username":"linaspurinis","name":"Linas","plan":"free"}""")
                else -> error("unexpected $request")
            }
        }
        val signIn = provider(service).signIn
        val requested = signIn.requestCode()
        assertEquals("https://mdblist.com/oauth/device/?user_code=ABCD-EFGH", requested.verificationUrlComplete)
        val device = service.to("/oauth/device-authorization/").single()
        assertEquals(mapOf("client_id" to "client-id", "scope" to "write"), device.form())
        // MDBList answers 400 to `application/x-www-form-urlencoded; charset=UTF-8`.
        assertEquals("application/x-www-form-urlencoded", device.contentType)

        val result = DeviceCodePoller.poll(requested, testScheduler.timeSource) { signIn.probe(requested) }
        val session = signIn.session(assertIs<DevicePoll.Success>(result).token)

        assertEquals(TrackerSession("access-1", "refresh-1", now + 2592000, "linaspurinis", now), session)
        assertEquals(
            mapOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to "device-code-1", "client_id" to "client-id"),
            service.to("/oauth/token/").first().form(),
        )
        assertEquals("Bearer access-1", service.to("/user").single().headers["Authorization"])
    }

    @Test
    fun anExpiredGoneOrDeniedGrantEndsThePolling() = runTest {
        for ((error, expected) in listOf("expired_token" to DevicePoll.Expired, "device_not_found" to DevicePoll.Expired, "access_denied" to DevicePoll.Denied)) {
            assertEquals(expected, provider(ScriptedService(this) { json("""{"error":"$error"}""", 400) }).signIn.probe(grant), error)
        }
        // An unknown answer keeps polling; the deadline still ends the flow.
        assertEquals(DevicePoll.Pending, provider(ScriptedService(this) { Answer(500) }).signIn.probe(grant))
    }

    @Test
    fun refreshingAsAPublicClient() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.form()["refresh_token"] == "refresh-1") {
                json("""{"access_token":"access-2","token_type":"Bearer","expires_in":2592000,"refresh_token":"refresh-2","scope":"write"}""")
            } else {
                json("""{"error":"invalid_grant"}""", 400)
            }
        }
        val old = TrackerSession("access-1", "refresh-1", now, "linaspurinis", now - 2592000)
        assertEquals(TrackerSession("access-2", "refresh-2", now + 2592000, "linaspurinis", now), provider(service).refresher.refresh(old))
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "refresh-1", "client_id" to "client-id"), service.requests.single().form())
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(service).refresher.refresh(old.copy(refreshToken = "refresh-x")) }.permanent)
    }

    @Test
    fun revokingSendsTheRefreshToken() = runTest {
        val service = ScriptedService(this) { Answer(200) }
        provider(service).revoke(TrackerSession("access-1", "refresh-1", now, "linaspurinis", now))
        val revoke = service.to("/oauth/revoke_token/").single()
        // A revoked access token goes on working until it expires; a revoked refresh token ends the grant.
        assertEquals(mapOf("token" to "refresh-1", "client_id" to "client-id"), revoke.form())
        assertEquals("application/x-www-form-urlencoded", revoke.contentType)
    }

    @Test
    fun scrobblesNestTheEpisodeInTheShowAndClampTheProgress() = runTest {
        val service = ScriptedService(this) { json("""{"id":1,"action":"start","progress":10}""", 201) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as RealtimeScrobble
        tracker.scrobble(episode, ScrobbleState.START, 10.123)
        tracker.scrobble(movie, ScrobbleState.SEEK, 50.0)
        tracker.scrobble(movie, ScrobbleState.STOP, 100.4)

        assertEquals(listOf("/v2/scrobble/start", "/v2/scrobble/start", "/v2/scrobble/stop"), service.requests.map { it.path })
        assertEquals(parse("""{"show":{"ids":{"tmdb":1396},"season":{"number":1,"episode":{"number":2}}},"progress":10.12,"app_name":"test-app","app_version":"1"}"""), parse(service.requests[0].body))
        // No TVDB id in MDBList's id block.
        assertEquals(parse("""{"movie":{"ids":{"imdb":"tt0111161","tmdb":278}},"progress":100.0,"app_name":"test-app","app_version":"1"}"""), parse(service.requests[2].body))
    }

    /** MDBList records a stop from `min_progress` (50 to 100, else 80), and answers 409 within a day of the last watch. */
    @Test
    fun aStopIsJudgedByTheCallersThreshold() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/v2/scrobble/stop") json("""{"watched_at":"2026-12-24T20:00:00Z","expires_at":"2026-12-25T20:00:00Z"}""", 409) else json("{}")
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as RealtimeScrobble
        for (watchedPercent in listOf(95, 30, null)) tracker.scrobble(movie, ScrobbleState.STOP, 96.0, watchedPercent)
        assertEquals(listOf<String?>("95", "50", "80"), service.requests.map { it.url.parameters["min_progress"] })
        // A history write only where the stop recorded nothing: watched by its credits before the threshold, or a
        // threshold lower than MDBList takes.
        tracker.reconcileWatchedAfterStop(movie, 60.0, watchedPercent = 60)
        assertEquals(0, service.to("/sync/watched").size)
        tracker.reconcileWatchedAfterStop(movie, 90.0, watchedPercent = 95)
        tracker.reconcileWatchedAfterStop(movie, 40.0, watchedPercent = 30)
        assertEquals(2, service.to("/sync/watched").size)
    }

    @Test
    fun watchedMarksCarryTheDateAndATvdbOnlyItemIsSkipped() = runTest {
        val service = ScriptedService(this) { json("""{"updated":{"movies":1},"not_found":{},"errors":[]}""") }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as RealtimeScrobble
        tracker.markWatched(episode, Instant.parse("2025-10-21T12:00:00Z"))
        tracker.reconcileWatchedAfterStop(movie, 80.0)
        tracker.markUnwatched(movie)
        val tvdbOnly = episode.copy(ids = ExternalIds(tvdb = 81189))
        tracker.markWatched(tvdbOnly)

        assertEquals(listOf("/sync/watched", "/sync/watched/remove"), service.requests.map { it.path })
        assertEquals(
            parse("""{"shows":[{"ids":{"tmdb":1396},"seasons":[{"number":1,"episodes":[{"number":2,"watched_at":"2025-10-21T12:00:00Z"}]}]}]}"""),
            parse(service.requests[0].body),
        )
        assertNull((tracker as EpisodeHistory).historyRowIdentity(tvdbOnly))
        assertEquals("tmdb=1396", tracker.historyRowIdentity(episode))
    }

    /** MDBList skips an undated watch of something watched before, so a rewatch marked by hand needs the time. */
    @Test
    fun aWatchWithoutADateIsSentAsNow() = runTest {
        val service = ScriptedService(this) { json("""{"updated":{"movies":1}}""") }
        provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)).markWatched(movie)
        assertEquals(
            parse("""{"movies":[{"ids":{"imdb":"tt0111161","tmdb":278},"watched_at":"${Instant.fromEpochSeconds(now)}"}]}"""),
            parse(service.requests.single().body),
        )
    }

    /** `not_found` "lists what didn't resolve", in a shape the schema leaves open. */
    @Test
    fun aHistoryWriteReturnsTheItemsMdblistDoesntKnow() = runTest {
        var answer = """{"updated":{},"not_found":{"movies":[{"ids":{"tmdb":278}}]},"errors":[]}"""
        val service = ScriptedService(this) { json(answer) }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as EpisodeHistory
        assertEquals(listOf(movie), tracker.writeHistory(listOf(HistoryItem(movie), HistoryItem(episode)), watched = true).map { it.context })
        // A count names no item, but a write of one item can only mean that one.
        answer = """{"updated":{},"not_found":{"movies":1}}"""
        assertEquals(listOf(movie), tracker.writeHistory(listOf(HistoryItem(movie)), watched = true).map { it.context })
        answer = """{"updated":{"movies":1},"not_found":{"movies":0},"errors":[]}"""
        assertEquals(emptyList(), tracker.writeHistory(listOf(HistoryItem(movie)), watched = true))
    }

    @Test
    fun aRejectedTokenRefreshesAndLimitsAreRateLimited() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.headers["Authorization"] == "Bearer access-1") json("""{"detail":"Invalid token"}""", 401) else json("{}")
        }
        val credentials = FakeCredentials(TrackerService.MDBLIST)
        provider(service).tracker(credentials).markWatched(movie)
        assertEquals(1, credentials.refreshes)

        val limited = ScriptedService(this) { json("""{"error":"API rate limit exceeded!"}""", 429, mapOf("Retry-After" to "120")) }
        val error = assertFailsWith<TrackerException.RateLimited> { provider(limited).tracker(FakeCredentials(TrackerService.MDBLIST)).markWatched(movie) }
        assertEquals(120, error.retryAfterSeconds)
    }

    @Test
    fun ratingsAreFoundInTheirKindsList() = runTest {
        val service = ScriptedService(this) { request ->
            when {
                request.path == "/sync/last_activities" -> json("""{"rated_at":"2025-10-21T14:00:00Z"}""")
                request.method == "GET" -> json(
                    """{"movies":[{"rating":8,"rated_at":"2025-10-21T14:00:00Z","movie":{"title":"The Shawshank Redemption","ids":{"imdb":"tt0111161","tmdb":278}}}],"shows":[],"seasons":[],"episodes":[],"pagination":{"total":1,"limit":100,"offset":0}}""",
                )
                else -> json("""{"updated":{"movies":1},"not_found":{},"errors":[]}""")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as Rating
        assertEquals(8, tracker.rating(RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 278))))
        tracker.clearRating(RatingTarget(RatingKind.MOVIE, ExternalIds(imdb = "tt0111161")))
        assertEquals(parse("""{"movies":[{"ids":{"imdb":"tt0111161"}}]}"""), parse(service.to("/sync/ratings/remove").single().body))
        assertFailsWith<TrackerException.Unsupported> { tracker.rate(RatingTarget(RatingKind.SHOW, ExternalIds(tvdb = 81189)), 7) }
    }

    @Test
    fun aRatingIsFoundOnALaterPage() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/sync/last_activities") return@ScriptedService json("""{"rated_at":"2025-10-21T14:00:00Z"}""")
            when (request.url.parameters["cursor"]) {
                null -> json("""{"movies":[{"rating":3,"movie":{"ids":{"tmdb":1}}}],"pagination":{"next_cursor":"a+b="}}""")
                "a+b=" -> json("""{"movies":[{"rating":8,"movie":{"ids":{"tmdb":278}}}]}""", headers = mapOf("X-Next-Cursor" to "c"))
                "c" -> json("""{"movies":[]}""")
                else -> error("unexpected $request")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as Rating
        assertEquals(8, tracker.rating(RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 278))))
        assertNull(tracker.rating(RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 5))))
        assertNull(tracker.rating(RatingTarget(RatingKind.SHOW, ExternalIds(tmdb = 5))))
        assertEquals(3, service.to("/sync/ratings").size, "one read of the three pages has every kind")
    }

    /** A removed rating moves only the journal's time, not `rated_at` (`/sync/last_activities`). */
    @Test
    fun aRatingRemovedElsewhereIsGoneFromTheKeptList() = runTest {
        var journalAt = "2025-10-21T14:00:00Z"
        var movies = """[{"rating":8,"movie":{"ids":{"tmdb":278}}}]"""
        val service = ScriptedService(this) { request ->
            if (request.path == "/sync/last_activities") {
                json("""{"rated_at":"2025-10-21T14:00:00Z","journal_at":"$journalAt"}""")
            } else {
                json("""{"movies":$movies}""")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MDBLIST)) as Rating
        val target = RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 278))
        assertEquals(8, tracker.rating(target))
        service.clockShift = 1.hours
        assertEquals(8, tracker.rating(target))
        assertEquals(1, service.to("/sync/ratings").size, "nothing changed: the list stays")

        service.clockShift = 2.hours
        journalAt = "2025-10-21T15:30:00Z"
        movies = "[]"
        assertNull(tracker.rating(target))
    }

    @Test
    fun aRatingMdblistDidntTakeFails() = runTest {
        for (answer in listOf("""{"updated":{},"not_found":{"movies":[{"ids":{"tmdb":278}}]}}""", """{"updated":{},"errors":["no such item"]}""")) {
            val tracker = provider(ScriptedService(this) { json(answer) }).tracker(FakeCredentials(TrackerService.MDBLIST)) as Rating
            assertFailsWith<TrackerException.Unsupported>(answer) { tracker.rate(RatingTarget(RatingKind.MOVIE, ExternalIds(tmdb = 278)), 8) }
        }
    }

    /** Movies and shows of a list keep its order, whether they come as one array or split. */
    @Test
    fun aListsRowsKeepItsOrder() = runTest {
        val show = """{"id":1,"rank":1,"title":"First","mediatype":"show","ids":{"tmdb":1},"description":"About it"}"""
        val movie = """{"id":2,"rank":2,"title":"Second","mediatype":"movie","ids":{"tmdb":2}}"""
        val season = """{"id":3,"rank":3,"title":"A season","mediatype":"season"}"""
        for (body in listOf("[$show,$movie,$season]", """{"movies":[$movie],"shows":[$show]}""")) {
            val service = ScriptedService(this) { json(body) }
            val catalog = provider(service).catalog(FakeCredentials(TrackerService.MDBLIST))
            val row = TrackerCatalog(TrackerService.MDBLIST, "watchlist", TrackerCatalog.Kind.WATCHLIST, type = null)
            val page = catalog.page(row)
            assertEquals(listOf("First" to CatalogType.SERIES, "Second" to CatalogType.MOVIE), page.items.map { it.name to it.type }, body)
            assertEquals("About it", page.items[0].description)
            assertEquals(listOf("Second"), catalog.page(row.copy(type = CatalogType.MOVIE)).items.map { it.name })
            assertEquals("true", service.requests[0].url.parameters["unified"])
            assertEquals("poster,description", service.requests[0].url.parameters["append_to_response"])
        }
    }

    /** MDBList's own lists are one per slug, films or shows by `mediatype`; an external list's info is no array. */
    @Test
    fun officialAndExternalListsAreReadAtTheirOwnAddresses() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/lists/official/trending" -> json("""[{"id":1,"name":"Trending Shows","slug":"trending"}]""")
                "/external/lists/123" -> json("""{"id":123,"name":"Imported","slug":"imported"}""")
                "/lists/official/trending/items", "/external/lists/123/items" -> json("""[{"id":1,"title":"Shōgun","mediatype":"show","ids":{"tmdb":126308}}]""")
                else -> error("unexpected $request")
            }
        }
        val catalog = provider(service).catalog(FakeCredentials(TrackerService.MDBLIST))
        val official = checkNotNull(catalog.publicList("https://mdblist.com/lists/official/shows/trending"))
        assertEquals("Trending Shows" to CatalogType.SERIES, official.name to official.type)
        assertEquals(listOf("Shōgun"), catalog.page(official).items.map { it.name })
        assertEquals(listOf<String?>("show", "show"), service.requests.map { it.url.parameters["mediatype"] })
        val external = checkNotNull(catalog.publicList("https://mdblist.com/lists/user/external/123"))
        assertEquals("Imported" to null, external.name to external.type)
        assertEquals(listOf("Shōgun"), catalog.page(external).items.map { it.name })
    }

    @Test
    fun theUsersListsAreRowsPagedByOffset() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/lists/user" -> json("""[{"id":1234,"name":"Sci-fi","slug":"sci-fi","items":150,"likes":0,"ranked":0}]""")
                "/lists/1234/items" -> {
                    assertEquals("100", request.url.parameters["offset"])
                    json(
                        """{"movies":[{"id":917496,"rank":1,"adult":0,"title":"Beetlejuice Beetlejuice","imdb_id":"tt2049403","tvdb_id":null,"ids":{"mdblist":"m917496","imdb":"tt2049403","tmdb":917496,"tvdb":null},"language":"en","mediatype":"movie","release_year":2024}],
                           "shows":[{"id":258902,"rank":2,"adult":0,"title":"English Teacher","imdb_id":"tt20782190","tvdb_id":421968,"mediatype":"show","release_year":2024}]}""",
                        headers = mapOf("X-Has-More" to "false"),
                    )
                }
                else -> error("unexpected $request")
            }
        }
        val catalog = provider(service).catalog(FakeCredentials(TrackerService.MDBLIST))
        val rows = catalog.catalogs()
        assertEquals(listOf(TrackerCatalog.Kind.WATCHLIST, TrackerCatalog.Kind.LIST), rows.map { it.kind })
        assertEquals("Sci-fi", rows[1].name)
        val page = catalog.page(rows[1], "100")
        assertEquals(listOf("tt2049403" to CatalogType.MOVIE, "tt20782190" to CatalogType.SERIES), page.items.map { it.idKey to it.type })
        assertEquals(2024, page.items[0].year)
        assertNull(page.next)
        // A list row the app stored and passes back names any id: only a list's number goes into the path.
        for (id in listOf("list.1234/../../user", "list.1234?x=1", "list.sci-fi")) {
            assertFailsWith<TrackerException.Unsupported>(id) { catalog.page(rows[1].copy(id = id), null) }
        }
        assertEquals(2, service.requests.size, "nothing asked for them")
    }

    @Test
    fun theWatchlistTakesTheDocumentedIdShape() = runTest {
        val service = ScriptedService(this) { json("""{"added":1,"existing":0,"not_found":0}""") }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.MDBLIST)) as TrackerWatchlist
        watchlist.addToWatchlist(WatchlistTarget(isMovie = true, ids = ExternalIds(imdb = "tt0111161", tmdb = 278, tvdb = 1)))
        watchlist.removeFromWatchlist(WatchlistTarget(isMovie = false, ids = ExternalIds(tmdb = 1396)))
        assertEquals(listOf("/watchlist/items/add", "/watchlist/items/remove"), service.requests.map { it.path })
        assertEquals(parse("""{"movies":[{"ids":{"imdb":"tt0111161","tmdb":278}}]}"""), parse(service.requests[0].body))
        assertEquals(parse("""{"shows":[{"ids":{"tmdb":1396}}]}"""), parse(service.requests[1].body))
    }

    /** The add's answer counts what MDBList couldn't find: then the title isn't on the list. */
    @Test
    fun aWatchlistAddOfATitleMdblistDoesntKnowFails() = runTest {
        for (answer in listOf("""{"added":0,"existing":0,"not_found":1}""", """{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":1,"shows":0}}""")) {
            val watchlist = provider(ScriptedService(this) { json(answer) }).catalog(FakeCredentials(TrackerService.MDBLIST)) as TrackerWatchlist
            assertFailsWith<TrackerException.Unsupported>(answer) { watchlist.addToWatchlist(WatchlistTarget(isMovie = true, ids = ExternalIds(tmdb = 424242))) }
        }
    }
}
