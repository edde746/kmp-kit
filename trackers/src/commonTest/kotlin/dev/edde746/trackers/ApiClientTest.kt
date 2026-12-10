package dev.edde746.trackers

import dev.edde746.trackers.anilist.AnilistProvider
import dev.edde746.trackers.client.Answer
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.json
import dev.edde746.trackers.client.parse
import dev.edde746.trackers.mal.MalProvider
import dev.edde746.trackers.mdblist.MdblistProvider
import dev.edde746.trackers.simkl.SimklProvider
import dev.edde746.trackers.trakt.TraktProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration

/**
 * An account's own requests go out as the library's do: the token, the app's registration and user agent, the 401
 * rule, the same failures, and the service's limits shared with the provider's other calls.
 */
class ApiClientTest {
    private val now = 1_790_000_000L
    private val app = TrackerApp("test-app", "1.0")

    @Test
    fun aTraktRequestCarriesTheAccountAndTheRegistrationAndAnswersItsHeadersAndJson() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.headers["Authorization"] == "Bearer access-1") {
                Answer(401)
            } else {
                Answer(200, """[{"type":"movie"}]""", mapOf("X-Pagination-Page-Count" to "7"))
            }
        }
        val credentials = FakeCredentials(TrackerService.TRAKT)
        val client = TraktProvider(service.http(TrackerService.TRAKT, userAgent = "test-app/1.0"), "client-id", null) { now }.client(credentials)
        val answer = client.get("/search/movie,show", "query=dune%20part%20two&limit=10")

        assertEquals(200, answer.status)
        assertEquals("7", answer.headers["X-Pagination-Page-Count"])
        assertEquals(parse("""[{"type":"movie"}]"""), answer.json)
        assertEquals(1, credentials.refreshes, "a 401 refreshed once and the request went again")
        val sent = service.requests.last()
        assertEquals("https://api.trakt.tv/search/movie,show?query=dune%20part%20two&limit=10", sent.url.toString())
        assertEquals(
            listOf("Bearer access-2", "2", "client-id", "test-app/1.0"),
            listOf("Authorization", "trakt-api-version", "trakt-api-key", "User-Agent").map { sent.headers[it] },
        )
    }

    @Test
    fun failuresAreTheLibrarysOwn() = runTest {
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/v2/anime/1/my_list_status" -> Answer(404, """{"error":"not_found"}""")
                else -> Answer(429, "", mapOf("Retry-After" to "30"))
            }
        }
        val mal = MalProvider(service.http(TrackerService.MYANIMELIST), "client-id") { now }.client(FakeCredentials(TrackerService.MYANIMELIST))
        assertEquals(404, assertFailsWith<TrackerException.Api> { mal.delete("/anime/1/my_list_status") }.status)
        assertEquals(30, assertFailsWith<TrackerException.RateLimited> { mal.get("/anime/ranking", "ranking_type=all") }.retryAfterSeconds)
    }

    @Test
    fun aMalListStatusIsAFormAndAnMdblistWriteIsJson() = runTest {
        val service = ScriptedService(this) { json("{}") }
        val mal = MalProvider(service.http(TrackerService.MYANIMELIST), "client-id") { now }.client(FakeCredentials(TrackerService.MYANIMELIST))
        mal.put("/anime/21/my_list_status", ApiBody.form(listOf("status" to "plan_to_watch")))
        val mdblist = MdblistProvider(service.http(TrackerService.MDBLIST), "client-id") { now }.client(FakeCredentials(TrackerService.MDBLIST))
        mdblist.post("/watchlist/items/add", ApiBody.json(buildJsonObject { put("movies", parse("""[{"imdb":"tt0111161"}]""")) }))

        val (put, post) = service.requests
        assertEquals("https://api.myanimelist.net/v2/anime/21/my_list_status", put.url.toString())
        assertEquals(mapOf("status" to "plan_to_watch"), put.form())
        assertEquals("application/x-www-form-urlencoded", put.contentType)
        assertEquals("https://api.mdblist.com/watchlist/items/add", post.url.toString())
        assertEquals(parse("""{"movies":[{"imdb":"tt0111161"}]}"""), parse(post.body))
        assertEquals("Bearer access-1", post.headers["Authorization"])
    }

    @Test
    fun aPathOutsideTheApiIsRefusedBeforeAnyRequest() = runTest {
        val service = ScriptedService(this) { json("{}") }
        val trakt = TraktProvider(service.http(TrackerService.TRAKT), "client-id", null) { now }.client(FakeCredentials(TrackerService.TRAKT))
        val simkl = SimklProvider(service.http(TrackerService.SIMKL), "v2-client", null, app, Duration.ZERO) { now }
            .client(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        val paths = listOf(
            "https://evil.example/x", "//evil.example/x", "users/me", "", "/a/../users/me", "/a/%2E%2e/users/me", "/..", "/./x",
            "/sync?x=1", "/sync#x", "/sync\nHost: x", "/a b",
        )
        for (path in paths) {
            assertFailsWith<IllegalArgumentException>(path) { trakt.get(path) }
            assertFailsWith<IllegalArgumentException>(path) { simkl.post(path) }
            assertFailsWith<IllegalArgumentException>(path) { simkl.record(path) }
        }
        for (query in listOf("?a=1", "a=1#x", "a=1 b", "a=\n")) {
            assertFailsWith<IllegalArgumentException>(query) { trakt.get("/sync", query) }
            assertFailsWith<IllegalArgumentException>(query) { simkl.redirect(query) }
        }
        assertEquals(emptyList(), service.requests)
    }

    @Test
    fun aSimklRequestNamesTheAppAndTheTokensRegistrationAndARecordGoesWithoutTheToken() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/redirect") Answer(302, headers = mapOf("Location" to "https://simkl.com/movies/53536/x")) else json("[]")
        }
        val simkl = SimklProvider(service.http(TrackerService.SIMKL), "v2-client", "v1-client", app, Duration.ZERO) { now }
        val client = simkl.client(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        client.get("/search/movie", "q=dune&limit=5")
        client.record("/movies/53536")
        assertEquals("https://simkl.com/movies/53536/x", client.redirect("to=simkl&imdb=tt0111161"))
        simkl.client(FakeCredentials(TrackerService.SIMKL, token = "ab".repeat(32))).get("/sync/activities")

        val (search, record, redirect, legacy) = service.requests
        assertEquals(listOf("v2-client", "test-app", "1.0", "dune"), listOf("client_id", "app-name", "app-version", "q").map { search.url.parameters[it] })
        assertEquals(listOf("Bearer simkl_at_1", "v2-client"), listOf(search.headers["Authorization"], search.headers["simkl-api-key"]))
        assertNull(record.headers["Authorization"])
        assertEquals("Bearer simkl_at_1", redirect.headers["Authorization"])
        assertEquals("v1-client", legacy.url.parameters["client_id"])
    }

    /** The hold is the provider's: a refusal of the library's own write holds the app's reads, and the other way round. */
    @Test
    fun simklsHoldIsSharedWithTheLibrarysOwnRequests() = runTest {
        var refuse = true
        val service = ScriptedService(this) { if (refuse) Answer(429, """{"error":"user_limit_exceeded"}""", mapOf("Retry-After" to "60")) else json("[]") }
        val simkl = SimklProvider(service.http(TrackerService.SIMKL), "v2-client", null, app, Duration.ZERO) { now }
        val credentials = FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")
        val movie = TrackerContext("m", "v", TrackerMediaKind.MOVIE, ExternalIds(imdb = "tt0111161"))
        assertFailsWith<TrackerException.RateLimited> { simkl.tracker(credentials).markWatched(movie) }
        refuse = false

        val client = simkl.client(credentials)
        assertEquals(60, assertFailsWith<TrackerException.RateLimited> { client.get("/sync/all-items/all/plantowatch") }.retryAfterSeconds)
        assertFailsWith<TrackerException.RateLimited> { client.record("/movies/53536") }
        assertFailsWith<TrackerException.RateLimited> { client.post("/sync/add-to-list", ApiBody.json(JsonObject(emptyMap()))) }
        assertEquals(1, service.requests.size, "held requests never reach Simkl")

        // The app's refusal holds the library's calls.
        val other = ScriptedService(this) { Answer(412, """{"error":"client_id_failed"}""") }
        val held = SimklProvider(other.http(TrackerService.SIMKL), "v2-client", null, app, Duration.ZERO) { now }
        assertFailsWith<TrackerException.RateLimited> { held.client(credentials).post("/sync/history/remove") }
        assertFailsWith<TrackerException.RateLimited> { held.tracker(credentials).markWatched(movie) }
        assertEquals(1, other.requests.size)
    }

    @Test
    fun anAnilistQueryAnswersItsDataAndFailsOnErrors() = runTest {
        val service = ScriptedService(this) { request ->
            if ("Viewer" in request.body) json("""{"data":{"Viewer":{"id":7}}}""") else json("""{"data":null,"errors":[{"message":"Invalid","status":400}]}""")
        }
        val anilist = AnilistProvider(service.http(TrackerService.ANILIST)) { now }.client(FakeCredentials(TrackerService.ANILIST))
        assertEquals(parse("""{"Viewer":{"id":7}}"""), anilist.query("query { Viewer { id } }"))
        val failure = assertFailsWith<TrackerException.Api> { anilist.query("query(\$id: Int) { Media(id: \$id) { id } }", buildJsonObject { put("id", 1) }) }
        assertEquals(ApiFailureCategory.GRAPHQL_ERRORS, failure.category)
        assertEquals(parse("""{"id":1}"""), parse(service.requests.last().body).let { (it as JsonObject)["variables"] })
        assertEquals("Bearer access-1", service.requests.last().headers["Authorization"])
    }
}
