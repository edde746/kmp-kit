package dev.edde746.trackers.client

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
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
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.writeString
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
    private fun get(path: String, followRedirects: Boolean = true) =
        TrackerHttp.Request(HttpMethod.Get, "https://api.example.com$path", followRedirects = followRedirects)

    private fun post(path: String, body: ApiBody? = null) = TrackerHttp.Request(HttpMethod.Post, "https://api.example.com$path", body = body)

    /** Values a rejected answer or a failing credential store carries: none may reach an exception's message or a log. */
    private val canaries = listOf("fint-access-Q7w9", "fint-refresh-R8x0", "fint-secret-U1a3")
    private val rejected = """{"access_token":"${canaries[0]}","refresh_token":"${canaries[1]}","secret":"${canaries[2]}"}"""

    private fun assertFree(text: String) {
        for (canary in canaries) assertFalse(canary in text, "kept $canary: $text")
    }

    private fun assertBodyFree(error: Throwable) = assertFree(generateSequence(error) { it.cause }.joinToString("\n") { "${it.message} $it" })

    @Test
    fun aBodyIsSentWithItsOwnContentType() = runTest {
        val service = ScriptedService(this) { json("{}") }
        val http = service.http(TrackerService.MYANIMELIST)
        http.send(post("/x", ApiBody.json(buildJsonObject { put("a", 1) })))
        http.send(post("/x", ApiBody.form(listOf("a" to "1"))))
        http.send(get("/x"))
        val types = service.requests.map { it.contentType }
        assertEquals("application/json", types[0])
        assertTrue(types[1]!!.startsWith("application/x-www-form-urlencoded"), types[1])
        assertNull(types[2], "no body, no content type")
    }

    /** A transport whose every answer is [body], read with a cap of [maxBodyBytes]. */
    private fun TestScope.answering(maxBodyBytes: Long, body: () -> ByteReadChannel) = TrackerHttp(
        HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { respond(body(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
                },
            ),
        ),
        TrackerService.TRAKT,
        testScheduler.timeSource,
        maxBodyBytes,
    )

    @Test
    fun anAnswerIsReadUpToTheCap() = runTest {
        val text = """{"a":1}"""
        assertEquals(text, answering(Long.MAX_VALUE) { ByteReadChannel(text) }.send(get("/x")).text, "no cap at all")
        assertEquals(text, answering(text.length.toLong()) { ByteReadChannel(text) }.send(get("/x")).text)
        assertFailsWith<TrackerException.Network> { answering(text.length - 1L) { ByteReadChannel(text) }.send(get("/x")) }
    }

    /** A connection that delivers [text] and is reset right after its last byte is taken, before anyone waits for more. */
    @OptIn(InternalAPI::class)
    private class Dropped(text: String) : ByteReadChannel {
        override val readBuffer = Buffer().apply { writeString(text) }
        override val isClosedForRead: Boolean get() = readBuffer.exhausted()
        override val closedCause: Throwable? get() = if (isClosedForRead) IOException("reset") else null

        override suspend fun awaitContent(min: Int): Boolean = closedCause?.let { throw it } ?: true

        override fun cancel(cause: Throwable?) = readBuffer.clear()
    }

    /** What arrived before the connection dropped is no answer, readable JSON or not. */
    @Test
    fun aConnectionDroppedInsideTheBodyIsNoAnswer() = runTest {
        assertFailsWith<IOException> { Dropped("""{"a":1}""").readUpTo(1_000) }
        assertFailsWith<TrackerException.Network> { answering(1_000) { Dropped("""{"a":1}""") }.send(get("/x")) }
    }

    @Test
    fun everyRequestNamesTheAppAsItsUserAgent() = runTest {
        val service = ScriptedService(this) { json("{}") }
        service.http(TrackerService.MDBLIST, userAgent = "app/1.2").send(get("/x"))
        service.http(TrackerService.MDBLIST, userAgent = "app/1.2").send(get("/x", followRedirects = false))
        assertEquals(listOf("app/1.2", "app/1.2"), service.requests.map { it.headers["User-Agent"] })
    }

    @Test
    fun anAnswerThatNeverComesTimesOutAsANetworkFailure() = runTest {
        val service = ScriptedService(this) { awaitCancellation() }
        val error = assertFailsWith<TrackerException.Network> {
            service.http(TrackerService.TRAKT).send(TrackerHttp.Request(HttpMethod.Get, "https://api.example.com/x", timeout = 5.seconds))
        }
        assertTrue(error.timedOut)
        assertEquals(5_000, testScheduler.currentTime)
        assertFalse(TrackerException.Network(TrackerService.TRAKT, IOException("reset")).timedOut)
    }

    @Test
    fun aRedirectIsFollowedUnlessTheCallerAsksAndTheAppsClientOutlivesTheRequest() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path == "/from") Answer(302, headers = mapOf("Location" to "https://api.example.com/to")) else json("{}")
        }
        val http = service.http(TrackerService.SIMKL)
        assertEquals(200, http.send(get("/from")).status)
        val unfollowed = http.send(get("/from", followRedirects = false))
        assertEquals(302, unfollowed.status)
        assertEquals("https://api.example.com/to", unfollowed.headers["Location"])
        // The app's client and its engine still work.
        assertEquals(200, http.send(get("/to")).status)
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
        assertEquals(302, http.send(get("/from", followRedirects = false)).status)
        assertEquals(302, http.send(get("/from", followRedirects = false)).status)
        assertEquals(200, http.send(get("/from")).status)
        assertEquals(listOf("/from app on", "/from app on", "/from app on", "/to app on"), seen)
        assertTrue(engine.coroutineContext[Job]!!.isActive, "the engine is the app's to close")
        app.close()
        // Closed with the app's client: a request fails as one through the app's client does.
        val viaApp = assertNotNull(runCatching { http.send(get("/to")) }.exceptionOrNull())
        val unfollowed = assertNotNull(runCatching { http.send(get("/from", followRedirects = false)) }.exceptionOrNull())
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
            http.authorized(credentials) { get("/settings") }
        }
        assertEquals(503, unavailable.status)
        assertBodyFree(unavailable)
        val limited = assertFailsWith<TrackerException.RateLimited> {
            http.authorized(credentials) { get("/limited") }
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
        for (path in listOf("/grant", "/odd", "/token")) TokenAnswers.devicePoll(http, http.send(post(path)))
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
            val poll = TokenAnswers.devicePoll(http, http.send(post("/token")))
            assertEquals(42.seconds, (poll as DevicePoll.SlowDown).retryAfter, body)
        }
    }

    /** A device code request the service had no room for may pass; one it refused is about the sign-in. */
    @Test
    fun aDeviceCodeRequestFailsTheSignInOnlyWhenItWasRefused() = runTest {
        val service = ScriptedService(this) { request ->
            Answer(request.path.substring(1).toInt(), """{"error":"invalid_client"}""", mapOf("Retry-After" to "7"))
        }
        val http = service.http(TrackerService.MDBLIST)
        suspend fun ask(status: Int) = TokenAnswers.deviceCodeGrant(http, http.send(post("/$status")), "https://example.com", 60, prefill = false)
        assertEquals(7, assertFailsWith<TrackerException.RateLimited> { ask(429) }.retryAfterSeconds)
        assertEquals(503, assertFailsWith<TrackerException.Api> { ask(503) }.status)
        assertFailsWith<TrackerException.SignIn> { ask(400) }
    }

    @Test
    fun aTokenAnswerWithoutAnExpiryIsRefused() {
        val token = buildJsonObject {
            put("access_token", "a")
            put("refresh_token", "r")
        }
        val failure = assertFailsWith<TrackerException.Auth> { TokenAnswers.session(TrackerService.TRAKT, token, 1) }
        assertFalse(failure.permanent)
    }

    /** RFC 6749 §6: an answer without a new refresh token leaves the old one valid. */
    @Test
    fun aRefreshAnswerWithoutARefreshTokenKeepsTheOldOne() {
        val token = buildJsonObject {
            put("access_token", "new")
            put("expires_in", 100)
        }
        val previous = TrackerSession("old", "refresh", 5, "carol", 1)
        assertEquals(TrackerSession("new", "refresh", 110, "carol", 10), TokenAnswers.session(TrackerService.SIMKL, token, 10, previous))
        assertTrue(assertFailsWith<TrackerException.Auth> { TokenAnswers.session(TrackerService.SIMKL, token, 10) }.permanent)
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
