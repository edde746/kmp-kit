package dev.edde746.trackers.client

import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.isTransientTrackerFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.assertNotNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The tracker services' shared transport: content types, methods, redirects, and failures that carry no part of an answer. */
class TrackerHttpTest {
    private val body = TrackerHttp.Body.Json(buildJsonObject { put("a", 1) })

    /** Values a rejected answer or a failing credential store carries: none may reach an exception's message or a log. */
    private val canaries = listOf("fint-access-Q7w9", "fint-refresh-R8x0", "fint-secret-U1a3")
    private val rejected = """{"access_token":"${canaries[0]}","refresh_token":"${canaries[1]}","secret":"${canaries[2]}"}"""

    private fun assertFree(text: String) {
        for (canary in canaries) assertFalse(canary in text, "kept $canary: $text")
    }

    private fun assertBodyFree(error: Throwable) = assertFree(generateSequence(error) { it.cause }.joinToString("\n") { "${it.message} $it" })

    @Test
    fun aJsonBodyIsSentAsJsonUnlessTheCallerNamedAContentType() = runTest {
        val service = ScriptedService(this) { json("{}") }
        val http = service.http(TrackerService.MYANIMELIST)
        http.send(HttpMethod.Post, "https://api.example.com/x", mapOf("Accept" to "application/json"), body)
        http.send(HttpMethod.Post, "https://api.example.com/x", mapOf("content-type" to "application/vnd.api+json"), body)
        http.send(HttpMethod.Get, "https://api.example.com/x")
        val types = service.requests.map { it.contentType }
        assertEquals("application/json", types[0])
        assertEquals("application/vnd.api+json", types[1], "matched case-insensitively")
        assertNull(service.requests[1].headers["Content-Type"], "not sent again as a header")
        assertNull(types[2], "no body, no content type")
    }

    @Test
    fun onlyTheTrackersMethodsAreSent() = runTest {
        val service = ScriptedService(this) { json("{}") }
        assertFailsWith<IllegalArgumentException> { service.http(TrackerService.TRAKT).send(HttpMethod.Head, "https://api.example.com/x") }
        assertEquals(emptyList(), service.requests)
    }

    @Test
    fun everyRequestNamesTheAppAsItsUserAgent() = runTest {
        val service = ScriptedService(this) { json("{}") }
        service.http(TrackerService.MDBLIST, userAgent = "app/1.2").send(HttpMethod.Get, "https://api.example.com/x")
        service.http(TrackerService.MDBLIST, userAgent = "app/1.2").send(HttpMethod.Get, "https://api.example.com/x", followRedirects = false)
        assertEquals(listOf("app/1.2", "app/1.2"), service.requests.map { it.headers["User-Agent"] })
    }

    @Test
    fun anAnswerThatNeverComesTimesOutAsANetworkFailure() = runTest {
        val service = ScriptedService(this) { awaitCancellation() }
        val error = assertFailsWith<TrackerException.Network> {
            service.http(TrackerService.TRAKT).send(HttpMethod.Get, "https://api.example.com/x", timeout = 5.seconds)
        }
        assertTrue(error.timedOut)
        assertEquals(5_000, testScheduler.currentTime)
        assertFalse(TrackerException.Network(TrackerService.TRAKT, kotlinx.io.IOException("reset")).timedOut)
    }

    @Test
    fun aRedirectIsFollowedUnlessTheCallerAsksAndTheAppsClientOutlivesTheRequest() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/from") Answer(302, headers = mapOf("Location" to "https://api.example.com/to")) else json("{}")
        }
        val http = service.http(TrackerService.SIMKL)
        assertEquals(200, http.send(HttpMethod.Get, "https://api.example.com/from").status)
        val unfollowed = http.send(HttpMethod.Get, "https://api.example.com/from", followRedirects = false)
        assertEquals(302, unfollowed.status)
        assertEquals("https://api.example.com/to", unfollowed.headers["Location"])
        // The app's client and its engine still work.
        assertEquals(200, http.send(HttpMethod.Get, "https://api.example.com/to").status)
        assertEquals(listOf("/from", "/to", "/from", "/to"), service.requests.map { it.path })
    }

    /**
     * The app's client policy (its default request, its plugins) holds for a request that doesn't follow redirects
     * too, and the engine stays open until the app closes its client.
     */
    @Test
    fun aRequestThatDoesntFollowRedirectsKeepsTheAppsClientConfiguration() = runTest {
        val seen = mutableListOf<String>()
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    seen += "${request.url.encodedPath} ${request.headers["X-App"]} ${request.headers["X-Plugin"]}"
                    if (request.url.encodedPath == "/from") {
                        respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://api.example.com/to"))
                    } else {
                        respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                }
            },
        )
        val plugin = createClientPlugin("TestPlugin") { onRequest { request, _ -> request.headers.append("X-Plugin", "on") } }
        val app = HttpClient(engine) {
            defaultRequest { header("X-App", "app") }
            install(plugin)
        }
        val http = TrackerHttp(app, TrackerService.SIMKL, testScheduler.timeSource, 1_000_000)
        assertEquals(302, http.send(HttpMethod.Get, "https://api.example.com/from", followRedirects = false).status)
        assertEquals(302, http.send(HttpMethod.Get, "https://api.example.com/from", followRedirects = false).status)
        assertEquals(200, http.send(HttpMethod.Get, "https://api.example.com/from").status)
        assertEquals(listOf("/from app on", "/from app on", "/from app on", "/to app on"), seen)
        assertTrue(engine.coroutineContext[Job]!!.isActive, "the engine is the app's to close")
        app.close()
        // Closed with the app's client: a request fails as one through the app's client does.
        val viaApp = assertNotNull(runCatching { http.send(HttpMethod.Get, "https://api.example.com/to") }.exceptionOrNull())
        val unfollowed = assertNotNull(runCatching { http.send(HttpMethod.Get, "https://api.example.com/from", followRedirects = false) }.exceptionOrNull())
        assertEquals(viaApp::class, unfollowed::class)
        assertEquals(4, seen.size)
    }

    @Test
    fun aRejectedAnswerBecomesATypedFailureWithoutItsBody() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/limited") Answer(429, rejected, mapOf("Retry-After" to "23")) else Answer(503, rejected)
        }
        val http = service.http(TrackerService.TRAKT)
        val credentials = FakeCredentials(TrackerService.TRAKT)
        val unavailable = assertFailsWith<TrackerException.Api> {
            http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Get, "https://api.example.com/settings")
        }
        assertEquals(503, unavailable.status)
        assertBodyFree(unavailable)
        val limited = assertFailsWith<TrackerException.RateLimited> {
            http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Get, "https://api.example.com/limited")
        }
        assertEquals(23, limited.retryAfterSeconds)
        assertBodyFree(limited)
    }

    @Test
    fun aCredentialsFailureNamesItsCauseByClassAndKeepsTheCause() {
        val cause = IllegalStateException("store at /home/user said ${canaries[0]}")
        val failure = TrackerException.Credentials(TrackerService.TRAKT, cause)
        assertFree(failure.message.orEmpty())
        assertEquals("trakt: credentials (IllegalStateException)", failure.message)
        assertTrue(failure.cause === cause)
    }

    /** A server's error text reaches a log only as one of the OAuth codes; anything else, however code-like, is a label. */
    @Test
    fun aDevicePollsUnknownErrorIsLoggedOnlyAsAKnownCode() = runTest {
        val logger = RecordingLogger()
        val service = ScriptedService(this) { request ->
            when (request.path) {
                "/grant" -> json("""{"error":"invalid_grant"}""", 400)
                "/odd" -> json("""{"error":"user_carol_at_example"}""", 400)
                else -> json("""{"error":"bad ${canaries[2]}"}""", 400)
            }
        }
        val http = service.http(TrackerService.SIMKL, logger = logger)
        for (path in listOf("/grant", "/odd", "/token")) TokenAnswers.devicePoll(http, http.send(HttpMethod.Post, "https://api.example.com$path"))
        val polls = logger.lines.filter { "device poll" in it }
        assertEquals(3, polls.size)
        assertTrue("error invalid_grant" in polls[0], polls[0])
        assertTrue("error unrecognised" in polls[1] && "carol" !in polls[1], polls[1])
        assertTrue("error unrecognised" in polls[2], polls[2])
        assertFree(logger.lines.joinToString("\n"))
    }

    /** A 429 throttles whatever its body says, and its Retry-After is kept. */
    @Test
    fun aThrottledPollWaitsItsRetryAfter() = runTest {
        for (body in listOf("", """{"error":"authorization_pending"}""", """{"error":"slow_down"}""")) {
            val service = ScriptedService(this) { Answer(429, body, mapOf("Retry-After" to "42")) }
            val http = service.http(TrackerService.MDBLIST)
            val poll = TokenAnswers.devicePoll(http, http.send(HttpMethod.Post, "https://api.example.com/token"))
            assertEquals(42.seconds, (poll as dev.edde746.trackers.DevicePoll.SlowDown).retryAfter, body)
        }
    }

    @Test
    fun aRefreshableTokenAnswerWithoutAnExpiryIsRefused() {
        val token = buildJsonObject {
            put("access_token", "a")
            put("refresh_token", "r")
        }
        val failure = assertFailsWith<TrackerException.Auth> { TokenAnswers.session(TrackerService.TRAKT, token, 1, refreshable = true) }
        assertFalse(failure.permanent)
        assertNull(TokenAnswers.session(TrackerService.ANILIST, token, 1, refreshable = false).expiresAt, "a token that doesn't refresh may last")
    }

    /** A failure that says nothing about a write is retried later without spending one of its attempts. */
    @Test
    fun transientFailuresAreTheOnesThatSayNothingAboutTheWrite() {
        val s = TrackerService.TRAKT
        assertTrue(isTransientTrackerFailure(TrackerException.Network(s, IllegalStateException("offline"))))
        assertTrue(isTransientTrackerFailure(TrackerException.RateLimited(s)))
        assertTrue(isTransientTrackerFailure(TrackerException.Auth(s, "refresh failed", 503, permanent = false)))
        assertFalse(isTransientTrackerFailure(TrackerException.Auth(s, "refresh failed", 400, permanent = true)))
        assertTrue(isTransientTrackerFailure(TrackerException.Api(s, 500)))
        assertFalse(isTransientTrackerFailure(TrackerException.Api(s, 404)))
        assertFalse(isTransientTrackerFailure(IllegalStateException("bug")))
    }
}
