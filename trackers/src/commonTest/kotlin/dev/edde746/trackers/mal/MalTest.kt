package dev.edde746.trackers.mal

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.RelayResult
import dev.edde746.trackers.SeriesProgress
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException

/**
 * MyAnimeList against its documented answers:
 * - tokens: https://myanimelist.net/apiconfig/references/authorization ("Refresh an access token")
 * - API v2: https://myanimelist.net/apiconfig/references/api/v2 (`GET /users/@me`, `GET /anime/{id}`,
 *   `PUT /anime/{id}/my_list_status`, `GET /users/{user}/animelist`, `GET /anime/ranking`)
 */
class MalTest {
    private val now = 1_790_000_000L

    private fun provider(service: ScriptedService) = MalProvider(service.http(TrackerService.MYANIMELIST), "client-id") { now }

    private fun episode(progress: Int) = TrackerContext(
        metaId = "kitsu:11",
        videoId = "kitsu:11:$progress",
        kind = TrackerMediaKind.EPISODE,
        anime = AnimeIds(mal = 21, kitsu = 11),
        animeEpisode = progress,
    )

    /** A list entry as `GET /anime/21?fields=num_episodes,my_list_status` answers it; `null` = not on the list. */
    private fun TestScope.entry(listStatus: String?, onPut: (Recorded) -> Unit = {}) = ScriptedService(this) { request ->
        when (request.method) {
            "GET" -> json("""{"id":21,"title":"One Punch Man","num_episodes":12${listStatus?.let { ""","my_list_status":$it""" }.orEmpty()}}""")
            "PUT" -> {
                onPut(request)
                json("""{"status":"watching","score":0,"num_episodes_watched":5,"is_rewatching":false,"updated_at":"2026-09-29T00:00:00+00:00"}""")
            }
            else -> error("unexpected $request")
        }
    }

    private suspend fun ScriptedService.watch(context: TrackerContext, watchedAt: Instant? = null): Map<String, String>? {
        (provider(this).tracker(FakeCredentials(TrackerService.MYANIMELIST))).markWatched(context, watchedAt)
        return requests.lastOrNull { it.method == "PUT" }?.form()
    }

    private suspend fun ScriptedService.unwatch(context: TrackerContext, unwatchedAt: Instant? = null): Map<String, String>? {
        provider(this).tracker(FakeCredentials(TrackerService.MYANIMELIST)).markUnwatched(context, unwatchedAt)
        return requests.lastOrNull { it.method == "PUT" }?.form()
    }

    @Test
    fun aRelaySessionKeepsTheRefreshTokenAndLooksUpTheName() = runTest {
        val service = ScriptedService(this) { json("""{"id":1,"name":"Xinil","joined_at":"2004-11-05T00:00:00+00:00"}""") }
        val session = provider(service).signIn.session(RelayResult("access-1", "refresh-1", 2_678_400))
        assertEquals(TrackerSession("access-1", "refresh-1", now + 2_678_400, "Xinil", now), session)
        assertEquals("/v2/users/@me", service.requests.single().path)

        assertFailsWith<TrackerException.SignIn> { provider(service).signIn.session(RelayResult("access-1", null, 2_678_400)) }
    }

    @Test
    fun refreshingGoesStraightToMyAnimeList() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.form()["refresh_token"] == "refresh-1") {
                json("""{"token_type":"Bearer","expires_in":2678400,"access_token":"access-2","refresh_token":"refresh-2"}""")
            } else {
                json("""{"error":"invalid_grant","message":"The refresh token is invalid."}""", 400)
            }
        }
        val old = TrackerSession("access-1", "refresh-1", now, "Xinil", now - 100)
        assertEquals(TrackerSession("access-2", "refresh-2", now + 2_678_400, "Xinil", now), provider(service).refresher.refresh(old))
        val request = service.requests.single()
        assertEquals("https://myanimelist.net/v1/oauth2/token", request.url.toString())
        assertEquals(mapOf("client_id" to "client-id", "grant_type" to "refresh_token", "refresh_token" to "refresh-1"), request.form())
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(service).refresher.refresh(old.copy(refreshToken = "refresh-x")) }.permanent)
    }

    /** Only a verdict on the grant ends the session: not the app's registration, and not a block of the caller. */
    @Test
    fun aRefusedRefreshIsPermanentOnlyWhenItIsAboutTheGrant() = runTest {
        suspend fun permanent(status: Int, error: String): Boolean {
            val service = ScriptedService(this) { json("""{"error":"$error"}""", status) }
            return assertFailsWith<TrackerException.Auth> { provider(service).refresher.refresh(TrackerSession("a", "r", now, null, now)) }.permanent
        }
        assertTrue(permanent(401, "invalid_request"))
        assertTrue(permanent(400, "invalid_grant"))
        for (error in listOf("invalid_client", "unauthorized_client", "unsupported_grant_type", "invalid_scope")) assertFalse(permanent(401, error), error)
        assertFalse(permanent(403, "invalid_grant"))
        assertFalse(permanent(500, "invalid_grant"))
    }

    /** "DoS detected etc." in the reference: the caller is blocked for a while, whatever it asked. */
    @Test
    fun a403IsATransientBlock() = runTest {
        val service = ScriptedService(this) { Answer(403, headers = mapOf("Retry-After" to "90")) }
        val credentials = FakeCredentials(TrackerService.MYANIMELIST)
        val blocked = assertFailsWith<TrackerException.RateLimited> { provider(service).tracker(credentials).markWatched(episode(1)) }
        assertEquals(90, blocked.retryAfterSeconds)
        assertTrue(blocked.transient)
        assertFailsWith<TrackerException.RateLimited> { provider(service).client(credentials).get("/anime/ranking") }
    }

    @Test
    fun progressIsWrittenAsTheAbsoluteEpisodeCount() = runTest {
        assertEquals(mapOf("num_watched_episodes" to "5", "status" to "watching"), entry(null).watch(episode(5)))
        // The last episode completes the entry; a claim past the total is capped.
        assertEquals(mapOf("num_watched_episodes" to "12", "status" to "completed"), entry(null).watch(episode(13)))
        val tracker = provider(entry(null)).tracker(FakeCredentials(TrackerService.MYANIMELIST)) as SeriesProgress
        assertEquals("21", tracker.seriesEntryId(episode(5)))
        assertEquals(7, tracker.seriesProgress(episode(5).copy(animeProgress = 7)))
    }

    @Test
    fun rewatchesAreKeptAndACompletedRewatchIsCounted() = runTest {
        // New progress on a completed entry starts a rewatch; its status stays completed.
        assertEquals(
            mapOf("num_watched_episodes" to "3", "is_rewatching" to "true"),
            entry("""{"status":"completed","num_episodes_watched":12,"is_rewatching":false,"num_times_rewatched":1}""").watch(episode(3)),
        )
        // Finishing a rewatch lands on completed with the count raised, as an absolute value.
        assertEquals(
            mapOf("num_watched_episodes" to "12", "status" to "completed", "is_rewatching" to "false", "num_times_rewatched" to "2"),
            entry("""{"status":"completed","num_episodes_watched":11,"is_rewatching":true,"num_times_rewatched":1}""").watch(episode(12)),
        )
    }

    /** A watch sent late from one device, after another finished the title, is no rewatch. */
    @Test
    fun aLateWatchLeavesAnEntryFinishedSinceAsItIs() = runTest {
        val finished = """{"status":"completed","num_episodes_watched":12,"is_rewatching":false,"updated_at":"2026-09-29T12:00:00+00:00"}"""
        assertNull(entry(finished).watch(episode(11), Instant.parse("2026-09-29T11:00:00Z")))
        assertEquals(
            mapOf("num_watched_episodes" to "3", "is_rewatching" to "true"),
            entry(finished).watch(episode(3), Instant.parse("2026-09-29T13:00:00Z")),
            "watched after it was finished",
        )
    }

    @Test
    fun anEarlierEpisodeNeverTakesAnEntryInProgressBackwards() = runTest {
        // Watching, at 8: episode 3 replayed or marked leaves it there; episode 8 again is written.
        assertNull(entry("""{"status":"watching","num_episodes_watched":8,"is_rewatching":false}""").watch(episode(3)))
        assertEquals(
            mapOf("num_watched_episodes" to "8", "status" to "watching"),
            entry("""{"status":"watching","num_episodes_watched":8,"is_rewatching":false}""").watch(episode(8)),
        )
    }

    /** Some list statuses carry the update form's name for the progress. */
    @Test
    fun eitherNameOfTheProgressIsRead() = runTest {
        assertNull(entry("""{"status":"watching","num_watched_episodes":8,"is_rewatching":false}""").watch(episode(3)))
    }

    @Test
    fun anEarlierEpisodeNeverTakesARewatchBackwards() = runTest {
        // A rewatch at 8, which MyAnimeList keeps as completed with is_rewatching: forward only, like any entry in progress.
        val rewatch = """{"status":"completed","num_episodes_watched":8,"is_rewatching":true,"num_times_rewatched":1}"""
        assertNull(entry(rewatch).watch(episode(3)))
        assertEquals(mapOf("num_watched_episodes" to "9", "is_rewatching" to "true"), entry(rewatch).watch(episode(9)))
    }

    @Test
    fun unwatchingTakesAnEntryBackToBeforeTheFirstEpisodeUnmarked() = runTest {
        val atFour = """{"status":"watching","num_episodes_watched":4,"is_rewatching":false}"""
        // From its first episode: back to 0. From episode 3: the two before it stay.
        assertEquals(mapOf("num_watched_episodes" to "0", "status" to "watching"), entry(atFour).unwatch(episode(1)))
        assertEquals(mapOf("num_watched_episodes" to "2", "status" to "watching"), entry(atFour).unwatch(episode(3)))
        // Episodes the entry hasn't reached: nothing to undo.
        assertNull(entry(atFour).unwatch(episode(5)))
        // A rewatch stays one.
        assertEquals(
            mapOf("num_watched_episodes" to "2", "is_rewatching" to "true"),
            entry("""{"status":"completed","num_episodes_watched":8,"is_rewatching":true,"num_times_rewatched":1}""").unwatch(episode(3)),
        )
        // Without the episode to start from, nothing is written, or even read.
        val unplaced = entry(atFour)
        assertNull(unplaced.unwatch(episode(4).copy(animeEpisode = null)))
        assertEquals(emptyList(), unplaced.requests.map { it.method })
    }

    @Test
    fun unwatchingNeverTouchesACompletedEntryOrOneMyAnimeListDoesNotKnow() = runTest {
        val completed = entry("""{"status":"completed","num_episodes_watched":12,"is_rewatching":false}""")
        assertNull(completed.unwatch(episode(1)))
        assertEquals(listOf("GET"), completed.requests.map { it.method })

        val unknown = ScriptedService(this) { Answer(404) }
        assertNull(unknown.unwatch(episode(1)))
        assertEquals(listOf("GET"), unknown.requests.map { it.method })
    }

    /** A film's one mark completes its entry, so taking the mark back plans it again. */
    @Test
    fun unwatchingAFilmPlansItsCompletedEntryUnlessItWasRewatched() = runTest {
        val film = episode(1).copy(kind = TrackerMediaKind.MOVIE, animeEpisode = null)
        assertEquals(
            mapOf("num_watched_episodes" to "0", "status" to "plan_to_watch"),
            entry("""{"status":"completed","score":8,"num_episodes_watched":1,"is_rewatching":false,"num_times_rewatched":0}""").unwatch(film),
        )
        assertNull(entry("""{"status":"completed","num_episodes_watched":1,"is_rewatching":false,"num_times_rewatched":1}""").unwatch(film))
    }

    /** An unmark sent late from one device, after another finished the film, takes nothing back. */
    @Test
    fun aLateUnmarkLeavesAFilmFinishedSinceAsItIs() = runTest {
        val film = episode(1).copy(kind = TrackerMediaKind.MOVIE, animeEpisode = null)
        val finished = """{"status":"completed","num_episodes_watched":1,"is_rewatching":false,"updated_at":"2026-09-29T12:00:00+00:00"}"""
        assertNull(entry(finished).unwatch(film, Instant.parse("2026-09-29T11:00:00Z")))
        assertEquals(
            mapOf("num_watched_episodes" to "0", "status" to "plan_to_watch"),
            entry(finished).unwatch(film, Instant.parse("2026-09-29T13:00:00Z")),
        )
    }

    @Test
    fun aWriteWhoseEntryCanNotBeReadFailsWithTheRead() = runTest {
        // Written blind, the unwatch would be lost and the rewatch of a completed entry written as watching: the read's
        // failure goes to the caller, which queues the write.
        val limited = ScriptedService(this) { Answer(429, headers = mapOf("Retry-After" to "30")) }
        assertEquals(30, assertFailsWith<TrackerException.RateLimited> { limited.unwatch(episode(1)) }.retryAfterSeconds)
        val failing = ScriptedService(this) { request -> if (request.method == "GET") Answer(503) else json("{}") }
        assertEquals(503, assertFailsWith<TrackerException.Api> { failing.watch(episode(3)) }.status)
        val unreachable = ScriptedService(this) { throw IOException("connection reset") }
        assertFailsWith<TrackerException.Network> { unreachable.unwatch(episode(1)) }
        for (service in listOf(limited, failing, unreachable)) assertEquals(listOf("GET"), service.requests.map { it.method })
    }

    @Test
    fun eachWriteReadsTheEntryAfresh() = runTest {
        var listStatus = """{"status":"plan_to_watch","num_episodes_watched":0,"is_rewatching":false}"""
        val service = ScriptedService(this) { request ->
            if (request.method == "GET") json("""{"id":21,"num_episodes":12,"my_list_status":$listStatus}""") else json("{}")
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MYANIMELIST))
        // Not started yet: the unwatch writes nothing. Then watched to 5 elsewhere: episode 3 leaves it there.
        tracker.markUnwatched(episode(1))
        listStatus = """{"status":"watching","num_episodes_watched":5,"is_rewatching":false}"""
        tracker.markWatched(episode(3))
        assertEquals(listOf("GET", "GET"), service.requests.map { it.method })
    }

    @Test
    fun scoresAreMyAnimeListsOwnOneToTen() = runTest {
        val service = entry("""{"status":"watching","score":8,"num_episodes_watched":4,"is_rewatching":false}""")
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MYANIMELIST)) as Rating
        val target = RatingTarget(RatingKind.SHOW, anime = AnimeIds(mal = 21))
        assertEquals(8, tracker.rating(target))
        tracker.rate(target, 11)
        assertEquals(mapOf("score" to "10"), service.requests.last().form())
        tracker.clearRating(target)
        assertEquals(mapOf("score" to "0"), service.requests.last().form())
        assertFailsWith<TrackerException.Unsupported> { tracker.rate(target.copy(anime = AnimeIds(anilist = 30276)), 5) }
        // Not on the list: no score.
        assertNull((provider(entry(null)).tracker(FakeCredentials(TrackerService.MYANIMELIST)) as Rating).rating(target))
    }

    @Test
    fun ratingATitleOffTheListPlansItAndClearingLeavesItOff() = runTest {
        val service = entry(null)
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.MYANIMELIST)) as Rating
        val target = RatingTarget(RatingKind.SHOW, anime = AnimeIds(mal = 21))
        tracker.clearRating(target)
        assertEquals(listOf("GET"), service.requests.map { it.method })
        tracker.rate(target, 8)
        assertEquals(mapOf("score" to "8", "status" to "plan_to_watch"), service.requests.last().form())
    }

    @Test
    fun aRejectedTokenRefreshesAndALimitIsRateLimited() = runTest {
        val service = ScriptedService(this) { request ->
            when {
                request.headers["Authorization"] == "Bearer access-1" -> Answer(401)
                request.method == "GET" -> json("""{"id":21,"num_episodes":12}""")
                else -> json("{}")
            }
        }
        val credentials = FakeCredentials(TrackerService.MYANIMELIST)
        provider(service).tracker(credentials).markWatched(episode(1))
        assertEquals(1, credentials.refreshes)
        assertEquals(listOf("GET", "GET", "PUT"), service.requests.map { it.method })

        val limited = ScriptedService(this) { request -> if (request.method == "GET") json("{}") else Answer(429, headers = mapOf("Retry-After" to "5")) }
        val error = assertFailsWith<TrackerException.RateLimited> { provider(limited).tracker(FakeCredentials(TrackerService.MYANIMELIST)).markWatched(episode(1)) }
        assertEquals(5, error.retryAfterSeconds)
    }

    @Test
    fun thePlanToWatchRowPagesByOffset() = runTest {
        val service = ScriptedService(this) { request ->
            assertEquals("/v2/users/@me/animelist", request.path)
            assertEquals("plan_to_watch", request.url.parameters["status"])
            json(
                """{"data":[
                    {"node":{"id":52991,"title":"Sousou no Frieren","main_picture":{"medium":"https://cdn.myanimelist.net/images/anime/1015/138006.jpg","large":"https://cdn.myanimelist.net/images/anime/1015/138006l.jpg"},"media_type":"tv","start_season":{"year":2023,"season":"fall"}},"list_status":{"status":"plan_to_watch"}},
                    {"node":{"id":50594,"title":"Suzume no Tojimari","media_type":"movie"},"list_status":{"status":"plan_to_watch"}}
                  ],"paging":{"next":"https://api.myanimelist.net/v2/users/@me/animelist?offset=100"}}""",
            )
        }
        val catalog = provider(service).catalog(FakeCredentials(TrackerService.MYANIMELIST))
        val page = catalog.page(catalog.catalogs().first())
        assertEquals(listOf("mal:52991" to CatalogType.SERIES, "mal:50594" to CatalogType.MOVIE), page.items.map { it.idKey to it.type })
        assertEquals("https://cdn.myanimelist.net/images/anime/1015/138006l.jpg", page.items[0].poster)
        assertEquals(2023, page.items[0].year)
        assertEquals("100", page.next)
    }

    /** The watchlist calls on one entry, `null` for none: the writes sent. */
    private suspend fun TestScope.watchlistWrites(entry: String?, outcome: WatchlistOutcome? = null, call: suspend TrackerWatchlist.(WatchlistTarget) -> WatchlistOutcome): List<Recorded> {
        val service = ScriptedService(this) { request ->
            if (request.method == "GET") json("""{"id":21${entry?.let { ""","my_list_status":$it""" }.orEmpty()}}""") else json("{}")
        }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.MYANIMELIST)) as TrackerWatchlist
        val answered = watchlist.call(WatchlistTarget(isMovie = false, anime = AnimeIds(mal = 21)))
        if (outcome != null) assertEquals(outcome, answered, "$entry")
        return service.requests.filter { it.method != "GET" }
    }

    @Test
    fun addingPlansATitleWithoutTouchingWhatWasWatched() = runTest {
        for (entry in listOf(null, """{"status":"dropped","score":0,"num_episodes_watched":0,"is_rewatching":false}""")) {
            assertEquals(mapOf("status" to "plan_to_watch"), watchlistWrites(entry) { addToWatchlist(it) }.single().form(), "$entry")
        }
        val kept = listOf(
            """{"status":"watching","score":0,"num_episodes_watched":4,"is_rewatching":false}""",
            """{"status":"completed","score":8,"num_episodes_watched":12,"is_rewatching":false}""",
            """{"status":"on_hold","score":0,"num_episodes_watched":0,"is_rewatching":false,"num_times_rewatched":1}""",
        )
        // Added to the watchlist and taken off again, it is as it was.
        for (entry in kept) {
            assertEquals(0, watchlistWrites(entry, WatchlistOutcome.KEPT_PROGRESS) { addToWatchlist(it) }.size, entry)
            assertEquals(0, watchlistWrites(entry, WatchlistOutcome.DONE) { addToWatchlist(it); removeFromWatchlist(it) }.size, entry)
        }
        assertEquals(0, watchlistWrites("""{"status":"plan_to_watch","num_episodes_watched":0}""", WatchlistOutcome.DONE) { addToWatchlist(it) }.size)
    }

    @Test
    fun removingDeletesOnlyAPlannedEntryWithNothingRecorded() = runTest {
        val delete = watchlistWrites("""{"status":"plan_to_watch","score":0,"num_episodes_watched":0,"is_rewatching":false}""") { removeFromWatchlist(it) }.single()
        assertEquals("DELETE /v2/anime/21/my_list_status", "${delete.method} ${delete.path}")
        val kept = listOf(
            null to WatchlistOutcome.DONE,
            """{"status":"watching","score":0,"num_episodes_watched":0}""" to WatchlistOutcome.DONE,
            """{"status":"plan_to_watch","score":0,"num_episodes_watched":3}""" to WatchlistOutcome.KEPT_PROGRESS,
            """{"status":"plan_to_watch","score":7,"num_episodes_watched":0}""" to WatchlistOutcome.KEPT_SCORE,
            """{"status":"plan_to_watch","score":0,"num_episodes_watched":0,"num_times_rewatched":1}""" to WatchlistOutcome.KEPT_PROGRESS,
        )
        for ((entry, outcome) in kept) assertEquals(0, watchlistWrites(entry, outcome) { removeFromWatchlist(it) }.size, "$entry")
    }

    @Test
    fun aTitleMyAnimeListDoesntKnowCantBePlanned() = runTest {
        val watchlist = provider(ScriptedService(this) { Answer(404) }).catalog(FakeCredentials(TrackerService.MYANIMELIST)) as TrackerWatchlist
        val target = WatchlistTarget(isMovie = false, anime = AnimeIds(mal = 1))
        assertFailsWith<TrackerException.Unsupported> { watchlist.addToWatchlist(target) }
        watchlist.removeFromWatchlist(target)
    }
}
