package dev.edde746.trackers.trakt

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.client.Answer
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.json
import dev.edde746.trackers.client.parse
import dev.edde746.trackers.ratings.RatingTitle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Trakt's calls without an account (developer.trakt.tv/docs/rate-limiting: unauthenticated calls share one quota), the
 * optional client secret of an older registration, and which ids a row or a score lookup takes.
 */
class TraktPublicTest {
    private fun provider(service: ScriptedService, secret: String? = null) =
        TraktProvider(service.http(TrackerService.TRAKT), "client-id", secret) { 1_790_000_000 }

    @Test
    fun a429InEitherPublicCallHoldsBothForItsRetryAfter() = runTest {
        var limited = true
        val service = ScriptedService(this) { request ->
            when {
                limited -> Answer(429, "", mapOf("Retry-After" to "30"))
                request.path.startsWith("/lists/") -> json("""{"name":"Best","ids":{"trakt":42}}""")
                else -> json("[]")
            }
        }
        val trakt = provider(service)
        assertNull(trakt.related.related(CatalogType.MOVIE, "tt0111161"))
        limited = false
        assertEquals(30, assertFailsWith<TrackerException.RateLimited> { trakt.lists.publicList("42") }.retryAfterSeconds)
        assertNull(trakt.related.related(CatalogType.SERIES, "tt0903747"))
        assertEquals(1, service.requests.size, "the hold keeps both off Trakt")

        advanceTimeBy(30.seconds + 1.milliseconds)
        assertEquals("Best", trakt.lists.publicList("42")?.name)
        assertEquals(emptyList(), trakt.related.related(CatalogType.SERIES, "tt0903747"))
        assertEquals(3, service.requests.size)
    }

    @Test
    fun relatedTitlesTakeAndKeepOnlyImdbIds() = runTest {
        val service = ScriptedService(this) {
            json(
                """[{"title":"A","year":2010,"ids":{"imdb":"tt1104001"},"images":{"poster":["walter-r2.trakt.tv/a.jpg"]}},
                   {"title":"Junk","ids":{"imdb":"not-an-id"}},{"title":"Blank","ids":{"imdb":""}},{"title":"None","ids":{"tmdb":5}}]""",
            )
        }
        val related = provider(service).related
        assertNull(related.related(CatalogType.MOVIE, "../users/me"), "a malformed id isn't asked")
        assertEquals(0, service.requests.size)
        val titles = related.related(CatalogType.MOVIE, "tt0111161")
        assertEquals(listOf("tt1104001"), titles?.map { it.ids.imdb })
        assertEquals("https://walter-r2.trakt.tv/a.jpg", titles?.single()?.poster)
    }

    @Test
    fun aRowItemKeepsAValidImdbIdAndATvdbOnlyShowItsTvdbId() {
        val junk = TraktCatalog.preview(parse("""{"title":"J","ids":{"imdb":"","tmdb":7}}""").jsonObject, CatalogType.MOVIE)
        assertEquals(ExternalIds(tmdb = 7), junk?.ids)
        assertNull(TraktCatalog.preview(parse("""{"title":"J","ids":{"imdb":"nm0000136"}}""").jsonObject, CatalogType.MOVIE))
        assertEquals(ExternalIds(tvdb = 81189), TraktCatalog.preview(parse("""{"title":"S","ids":{"tvdb":81189}}""").jsonObject, CatalogType.SERIES)?.ids)
    }

    @Test
    fun aRegistrationsSecretGoesOnEveryOauthBodyAndNowhereElse() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/oauth/device/code" -> json("""{"device_code":"dc","user_code":"UC","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":5}""")
                "/oauth/token" -> json("""{"access_token":"a2","refresh_token":"r2","expires_in":86400,"created_at":1}""")
                "/oauth/device/token", "/oauth/revoke" -> Answer(200, "{}")
                else -> json("""{"user":{"username":"sean"}}""")
            }
        }
        val trakt = provider(service, secret = "client-secret")
        trakt.signIn.requestCode()
        trakt.signIn.probe(DeviceCodeGrant("dc", "UC", "https://trakt.tv/activate", null, 600, 5))
        trakt.refresher.refresh(TrackerSession("a1", "r1", 2, null, 1))
        trakt.revoke(TrackerSession("a1", "r1", 2, null, 1))
        trakt.signIn.account(TrackerSession("a1", "r1", 2, null, 1))
        val oauth = service.requests.filter { it.path.startsWith("/oauth/") }
        assertEquals(4, oauth.size)
        for (request in oauth) assertEquals("client-secret", request.field("client_secret"), request.path)
        assertNull(service.requests.single { it.path == "/users/settings" }.url.parameters["client_secret"])

        val withoutSecret = ScriptedService(this) { Answer(200, "{}") }
        provider(withoutSecret).revoke(TrackerSession("a1", "r1", 2, null, 1))
        assertNull(withoutSecret.requests.single().field("client_secret"))
    }

    @Test
    fun aScoreIsAskedByTheTraktIdOrSlugTheAppHasWithoutALookup() = runTest {
        val service = ScriptedService(this) { json("""{"rating":8.5,"votes":100}""") }
        val ratings = provider(service).ratings(FakeCredentials(TrackerService.TRAKT))
        ratings.ratings(RatingTitle(movie = true, ids = ExternalIds(tmdb = 1), trakt = 12601))
        ratings.ratings(RatingTitle(movie = false, ids = ExternalIds(tmdb = 1), traktSlug = "breaking-bad"))
        assertEquals(listOf("/movies/12601/ratings", "/shows/breaking-bad/ratings"), service.requests.map { it.path })
    }

    /** Slugs are only unique to their user; the row keeps the list's own number. */
    @Test
    fun aUsersListIsLookedUpUnderItsUser() = runTest {
        val service = ScriptedService(this) { json("""{"name":"Best picture","ids":{"trakt":42,"slug":"best-picture"}}""") }
        val lists = provider(service).lists
        val row = lists.publicList("https://trakt.tv/users/someone/lists/best-picture?sort=rank")
        assertEquals("42" to "Best picture", row?.let { it.id to it.name })
        assertEquals(listOf("/users/someone/lists/best-picture"), service.requests.map { it.path })
        assertNull(lists.publicList("best-picture"))
        assertEquals(1, service.requests.size, "a slug alone isn't asked")
    }

    @Test
    fun aPublicListRowRefusesAnythingButANumericId() = runTest {
        val lists = provider(ScriptedService(this) { error("nothing asked") }).lists
        assertFailsWith<TrackerException.Unsupported> {
            lists.page(TrackerCatalog(TrackerService.TRAKT, "../users/me", TrackerCatalog.Kind.PUBLIC_LIST, type = null))
        }
    }
}
