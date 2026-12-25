package dev.edde746.trackers.anilist

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ApiFailureCategory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.RelayResult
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * AniList against its documented answers (docs.anilist.co):
 * - errors in a 200 body: https://docs.anilist.co/guide/graphql/errors
 * - rate limits (429, `Retry-After`): https://docs.anilist.co/guide/rate-limiting
 * - authenticated requests and token lifetime: https://docs.anilist.co/guide/auth/authenticated-requests
 * - `SaveMediaListEntry`, `MediaListCollection`, `Page`, score formats: https://docs.anilist.co/guide/graphql/mutations,
 *   https://docs.anilist.co/guide/graphql/queries/media-list, https://docs.anilist.co/reference/enum/scoreformat
 */
class AnilistTest {
    private val now = 1_790_000_000L

    private fun provider(service: ScriptedService, clock: Long = now) = AnilistProvider(service.http(TrackerService.ANILIST)) { clock }

    private val episode = TrackerContext(
        metaId = "anilist:21",
        videoId = "anilist:21:5",
        kind = TrackerMediaKind.EPISODE,
        anime = AnimeIds(anilist = 21),
        animeEpisode = 5,
    )

    private val Recorded.query: String get() = field("query").orEmpty()

    private val Recorded.variables: JsonObject get() = checkNotNull(json()["variables"]).jsonObject

    @Test
    fun aRelaySessionLastsAYearAndLooksUpTheViewer() = runTest {
        val service = ScriptedService(this) { json("""{"data":{"Viewer":{"name":"Josh"}}}""") }
        val session = provider(service).signIn.session(RelayResult("access-1", refreshToken = null, expiresInSeconds = null))
        assertEquals(TrackerSession("access-1", null, now + 365L * 24 * 60 * 60, "Josh", now), session)
        assertEquals("Bearer access-1", service.requests.single().headers["Authorization"])
        assertNull(provider(service).refresher)
    }

    @Test
    fun aRefusedTokenSignsTheAccountOutAndErrorsMapToTheirKinds() = runTest {
        val credentials = FakeCredentials(TrackerService.ANILIST)
        // AniList answers a dead token with a 400.
        val refused = ScriptedService(this) { json("""{"data":null,"errors":[{"message":"Invalid token","status":400}]}""", 400) }
        val auth = assertFailsWith<TrackerException.Auth> { provider(refused).tracker(credentials).markWatched(episode) }
        assertTrue(auth.permanent)
        assertTrue(credentials.invalidated)
        assertEquals(0, credentials.refreshes)

        val unauthorized = FakeCredentials(TrackerService.ANILIST)
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(ScriptedService(this) { Answer(401) }).tracker(unauthorized).markWatched(episode) }.permanent)
        assertTrue(unauthorized.invalidated)

        // Any other 400 is about the request.
        val kept = FakeCredentials(TrackerService.ANILIST)
        val bad = ScriptedService(this) { json("""{"data":null,"errors":[{"message":"Validation error","status":400}]}""", 400) }
        assertEquals(400, assertFailsWith<TrackerException.Api> { provider(bad).tracker(kept).markWatched(episode) }.status)
        assertEquals(false, kept.invalidated)

        val limited = ScriptedService(this) {
            Answer(429, """{"data":null,"errors":[{"message":"Too Many Requests.","status":429}]}""", mapOf("Retry-After" to "30", "X-RateLimit-Remaining" to "0"))
        }
        val error = assertFailsWith<TrackerException.RateLimited> {
            (provider(limited).tracker(FakeCredentials(TrackerService.ANILIST)) as Rating).rating(RatingTarget(RatingKind.SHOW, anime = AnimeIds(anilist = 21)))
        }
        assertEquals(30, error.retryAfterSeconds)

        // A 200 may still carry errors.
        val invalid = ScriptedService(this) {
            json("""{"data":null,"errors":[{"message":"validation","status":400,"locations":[{"line":2,"column":3}],"validation":{"score":["The score may not be greater than 100."]}}]}""")
        }
        val api = assertFailsWith<TrackerException.Api> {
            (provider(invalid).tracker(FakeCredentials(TrackerService.ANILIST)) as Rating).rate(RatingTarget(RatingKind.SHOW, anime = AnimeIds(anilist = 21)), 8)
        }
        assertEquals(ApiFailureCategory.GRAPHQL_ERRORS, api.category)
        assertEquals(false, api.transient)
    }

    /** docs.anilist.co/guide/considerations: a suspended API answers 403 with an error that says so. */
    @Test
    fun aSuspendedApiOrABlockIsWaitedOutAndAnyOther403IsAnAnswer() = runTest {
        suspend fun refusal(body: String): TrackerException =
            assertFailsWith<TrackerException>(body) { provider(ScriptedService(this) { Answer(403, body) }).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode) }
        val suspended = """{"errors":[{"message":"The AniList API has been temporarily disabled due to severe stability issues.","status":403}]}"""
        for (body in listOf(suspended, "<html>Attention Required! | Cloudflare</html>", "")) {
            assertTrue(assertIs<TrackerException.RateLimited>(refusal(body), body).retryAfterSeconds!! >= 600, body)
        }
        assertEquals(false, refusal("""{"errors":[{"message":"Private media list","status":403}]}""").transient)
    }

    /** A watch sent late from one device, after another finished the title, is no rewatch. */
    @Test
    fun aLateWatchLeavesAnEntryFinishedSinceAsItIs() = runTest {
        val service = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) json("""{"data":{"SaveMediaListEntry":{"id":1}}}""") else json("""{"data":{"Media":{"episodes":12,"mediaListEntry":{"status":"COMPLETED","repeat":0,"progress":12,"updatedAt":$now}}}}""")
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.ANILIST))
        tracker.markWatched(episode, Instant.fromEpochSeconds(now - 60))
        assertTrue(service.requests.none { "SaveMediaListEntry" in it.query })
        tracker.markWatched(episode, Instant.fromEpochSeconds(now + 60))
        assertEquals(parse("""{"mediaId":21,"progress":5,"status":"REPEATING"}"""), service.requests.last().variables)
    }

    @Test
    fun progressKeepsARepeatingEntryAndCountsACompletedRewatch() = runTest {
        fun service(entry: String) = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) json("""{"data":{"SaveMediaListEntry":{"id":1}}}""") else json("""{"data":{"Media":{"episodes":12,"mediaListEntry":$entry}}}""")
        }

        val repeating = service("""{"status":"REPEATING","repeat":1,"progress":4}""")
        provider(repeating).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode)
        assertEquals(parse("""{"mediaId":21,"progress":5,"status":"REPEATING"}"""), repeating.requests.last().variables)

        val finishing = service("""{"status":"REPEATING","repeat":1,"progress":11}""")
        provider(finishing).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode.copy(animeEpisode = 12))
        assertEquals(parse("""{"mediaId":21,"progress":12,"status":"COMPLETED","repeat":2}"""), finishing.requests.last().variables)
        assertTrue("\$repeat: Int" in finishing.requests.last().query)

        val fresh = service("null")
        provider(fresh).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode)
        assertEquals(parse("""{"mediaId":21,"progress":5,"status":"CURRENT"}"""), fresh.requests.last().variables)
        assertTrue("repeat" !in fresh.requests.last().query)
    }

    @Test
    fun anEarlierEpisodeNeverTakesProgressBackwards() = runTest {
        fun service(entry: String) = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) json("""{"data":{"SaveMediaListEntry":{"id":1}}}""") else json("""{"data":{"Media":{"episodes":12,"mediaListEntry":$entry}}}""")
        }
        // In progress or repeating at 8: episode 5 replayed or marked leaves the entry as it is.
        for (status in listOf("CURRENT", "REPEATING")) {
            val ahead = service("""{"status":"$status","repeat":1,"progress":8}""")
            provider(ahead).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode)
            assertTrue(ahead.requests.none { "SaveMediaListEntry" in it.query }, status)
        }
        // A completed entry is the one that goes back: episode 5 on it starts a rewatch.
        val completed = service("""{"status":"COMPLETED","repeat":1,"progress":12}""")
        provider(completed).tracker(FakeCredentials(TrackerService.ANILIST)).markWatched(episode)
        assertEquals(parse("""{"mediaId":21,"progress":5,"status":"REPEATING"}"""), completed.requests.last().variables)
    }

    @Test
    fun aWriteWhoseEntryCanNotBeReadFailsWithTheReadAndAnIdAniListDoesNotKnowIsNoEntry() = runTest {
        // Written blind, the unwatch would be lost and the rewatch of a completed entry written as CURRENT: the read's
        // failure goes to the caller, which queues the write.
        val failing = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) json("""{"data":{"SaveMediaListEntry":{"id":1}}}""") else Answer(503)
        }
        val tracker = provider(failing).tracker(FakeCredentials(TrackerService.ANILIST))
        assertEquals(503, assertFailsWith<TrackerException.Api> { tracker.markWatched(episode) }.status)
        assertEquals(503, assertFailsWith<TrackerException.Api> { tracker.markUnwatched(episode) }.status)
        assertTrue(failing.requests.none { "SaveMediaListEntry" in it.query })

        // An id AniList doesn't know answers 404 "Not Found.": there is no entry to take back.
        val unknown = ScriptedService(this) { json("""{"data":{"Media":null},"errors":[{"message":"Not Found.","status":404}]}""", 404) }
        provider(unknown).tracker(FakeCredentials(TrackerService.ANILIST)).markUnwatched(episode)
        assertEquals(1, unknown.requests.size)
    }

    @Test
    fun scoresAreSentAndReadAsPoint100() = runTest {
        var scoreRaw = 85
        val service = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) {
                json("""{"data":{"SaveMediaListEntry":{"id":1}}}""")
            } else {
                json("""{"data":{"Media":{"mediaListEntry":{"scoreRaw":$scoreRaw}}}}""")
            }
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.ANILIST)) as Rating
        val target = RatingTarget(RatingKind.SHOW, anime = AnimeIds(anilist = 21))
        assertEquals(9, tracker.rating(target))
        scoreRaw = 4
        assertEquals(1, tracker.rating(target))
        scoreRaw = 0
        assertNull(tracker.rating(target))

        tracker.rate(target, 7)
        assertEquals(parse("""{"mediaId":21,"scoreRaw":70}"""), service.requests.last().variables)
        tracker.clearRating(target)
        assertEquals(parse("""{"mediaId":21,"scoreRaw":0}"""), service.requests.last().variables)
        assertFailsWith<TrackerException.Unsupported> { tracker.rate(target.copy(kind = RatingKind.EPISODE), 7) }
    }

    /** AniList files an entry created by a score alone as being watched since today. */
    @Test
    fun ratingATitleOffTheListPlansItAndClearingLeavesItOff() = runTest {
        val service = ScriptedService(this) { request ->
            if ("SaveMediaListEntry" in request.query) json("""{"data":{"SaveMediaListEntry":{"id":1}}}""") else json("""{"data":{"Media":{"episodes":12,"mediaListEntry":null}}}""")
        }
        val tracker = provider(service).tracker(FakeCredentials(TrackerService.ANILIST)) as Rating
        val target = RatingTarget(RatingKind.SHOW, anime = AnimeIds(anilist = 21))
        tracker.clearRating(target)
        assertTrue(service.requests.none { "SaveMediaListEntry" in it.query })
        tracker.rate(target, 7)
        assertTrue("status: PLANNING" in service.requests.last().query)
        assertEquals(parse("""{"mediaId":21,"scoreRaw":70}"""), service.requests.last().variables)
    }

    @Test
    fun thePlanningRowTakesEachEntryOnceFromStatusAndCustomLists() = runTest {
        val service = ScriptedService(this) { request ->
            if ("Viewer" in request.query) {
                json("""{"data":{"Viewer":{"id":5}}}""")
            } else {
                assertEquals(5, request.variables["userId"].toString().toInt())
                json(
                    """{"data":{"MediaListCollection":{"hasNextChunk":true,"lists":[
                      {"isCustomList":false,"entries":[
                        {"media":{"id":154587,"format":"TV","seasonYear":2023,"title":{"userPreferred":"Sousou no Frieren","english":"Frieren"},"coverImage":{"extraLarge":"https://s4.anilist.co/file/anilistcdn/media/anime/cover/large/bx154587.jpg"}}},
                        {"media":{"id":142770,"format":"MOVIE","startDate":{"year":2022},"title":{"romaji":"Suzume no Tojimari"}}}
                      ]},
                      {"isCustomList":true,"entries":[{"media":{"id":1,"format":"TV","title":{"romaji":"Hidden from the status lists"}}}]},
                      {"isCustomList":false,"entries":[{"media":{"id":154587,"format":"TV","title":{"romaji":"Again"}}}]}
                    ]}}}""",
                )
            }
        }
        val catalog = provider(service).catalog(FakeCredentials(TrackerService.ANILIST))
        val page = catalog.page(catalog.catalogs().first())
        assertEquals(
            listOf("anilist:154587" to CatalogType.SERIES, "anilist:142770" to CatalogType.MOVIE, "anilist:1" to CatalogType.SERIES),
            page.items.map { it.idKey to it.type },
        )
        assertEquals("Sousou no Frieren", page.items[0].name)
        assertEquals(2022, page.items[1].year)
        assertEquals("2", page.next)
    }

    /** The watchlist calls on one entry, `null` for none: the mutations sent. */
    private suspend fun TestScope.watchlistWrites(entry: String?, outcome: WatchlistOutcome? = null, call: suspend TrackerWatchlist.(WatchlistTarget) -> WatchlistOutcome): List<Recorded> {
        val service = ScriptedService(this) { request ->
            when {
                "DeleteMediaListEntry" in request.query -> json("""{"data":{"DeleteMediaListEntry":{"deleted":true}}}""")
                "SaveMediaListEntry" in request.query -> json("""{"data":{"SaveMediaListEntry":{"id":9}}}""")
                else -> json("""{"data":{"Media":{"id":21,"mediaListEntry":$entry}}}""")
            }
        }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.ANILIST)) as TrackerWatchlist
        val answered = watchlist.call(WatchlistTarget(isMovie = false, anime = AnimeIds(anilist = 21)))
        if (outcome != null) assertEquals(outcome, answered, "$entry")
        return service.requests.filter { "mutation" in it.query }
    }

    @Test
    fun addingPlansATitleWithoutTouchingWhatWasWatched() = runTest {
        val untouched = """"progress":0,"repeat":0,"score":0"""
        for (entry in listOf(null, """{"id":9,"status":"DROPPED",$untouched}""")) {
            val write = watchlistWrites(entry) { addToWatchlist(it) }.single()
            assertTrue("status: PLANNING" in write.query && "progress" !in write.query, "$entry")
        }
        val kept = listOf(
            """{"id":9,"status":"PLANNING",$untouched}""",
            """{"id":9,"status":"CURRENT","progress":4,"repeat":0,"score":0}""",
            """{"id":9,"status":"COMPLETED","progress":12,"repeat":0,"score":8}""",
            """{"id":9,"status":"PAUSED","progress":0,"repeat":1,"score":0}""",
        )
        for (entry in kept) {
            val outcome = if ("PLANNING" in entry) WatchlistOutcome.DONE else WatchlistOutcome.KEPT_PROGRESS
            assertEquals(0, watchlistWrites(entry, outcome) { addToWatchlist(it) }.size, entry)
            // Added to the watchlist and taken off again, it is as it was.
            if ("PLANNING" !in entry) assertEquals(0, watchlistWrites(entry) { addToWatchlist(it); removeFromWatchlist(it) }.size, entry)
        }
    }

    @Test
    fun removingDeletesOnlyAPlannedEntryWithNothingRecorded() = runTest {
        val delete = watchlistWrites("""{"id":9,"status":"PLANNING","progress":0,"repeat":0,"score":0}""") { removeFromWatchlist(it) }.single()
        assertEquals(parse("""{"id":9}"""), delete.variables)
        val kept = listOf(
            null to WatchlistOutcome.DONE,
            """{"id":9,"status":"CURRENT","progress":0,"repeat":0,"score":0}""" to WatchlistOutcome.DONE,
            """{"id":9,"status":"PLANNING","progress":3,"repeat":0,"score":0}""" to WatchlistOutcome.KEPT_PROGRESS,
            """{"id":9,"status":"PLANNING","progress":0,"repeat":2,"score":0}""" to WatchlistOutcome.KEPT_PROGRESS,
            """{"id":9,"status":"PLANNING","progress":0,"repeat":0,"score":7.5}""" to WatchlistOutcome.KEPT_SCORE,
        )
        for ((entry, outcome) in kept) assertEquals(0, watchlistWrites(entry, outcome) { removeFromWatchlist(it) }.size, "$entry")
    }

    @Test
    fun aTitleAniListDoesntKnowCantBePlannedAndHasNothingToRemove() = runTest {
        val service = ScriptedService(this) { json("""{"data":{"Media":null},"errors":[{"message":"Not Found.","status":404}]}""", 404) }
        val watchlist = provider(service).catalog(FakeCredentials(TrackerService.ANILIST)) as TrackerWatchlist
        val target = WatchlistTarget(isMovie = false, anime = AnimeIds(anilist = 1))
        assertFailsWith<TrackerException.Unsupported> { watchlist.addToWatchlist(target) }
        watchlist.removeFromWatchlist(target)
    }

    /** AniList may answer a media it doesn't know with HTTP 200, `data: null` and an error whose status is 404. */
    @Test
    fun aNotFoundErrorInAnOkAnswerIsNoScore() = runTest {
        val service = ScriptedService(this) { json("""{"data":null,"errors":[{"message":"Not Found.","status":404}]}""") }
        assertEquals(emptyList(), provider(service).ratings(FakeCredentials(TrackerService.ANILIST)).ratings(RatingTitle(false, ExternalIds(), AnimeIds(anilist = 1))))
        val other = ScriptedService(this) { json("""{"data":null,"errors":[{"message":"Validation error","status":400}]}""") }
        val failure = assertFailsWith<TrackerException.Api> { provider(other).ratings(FakeCredentials(TrackerService.ANILIST)).ratings(RatingTitle(false, ExternalIds(), AnimeIds(anilist = 1))) }
        assertEquals(ApiFailureCategory.GRAPHQL_ERRORS, failure.category)
    }
}
