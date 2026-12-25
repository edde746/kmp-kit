package dev.edde746.trackers.simkl

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.SignedInAccount
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.client.Answer
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.json
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.client.RecordingLogger
import dev.edde746.trackers.isTransientTrackerFailure
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The account's Simkl calls while AUTH V1 retires (api.simkl.org/guides/migrating-v1-to-v2): each request names the
 * registration of its token, a V2 token refreshes on a 401 and a V1 one ends the session; Simkl's refusals hold the
 * requests they cover until their wait is over (api.simkl.org/resources/rate-limits); writes go a second apart;
 * disconnecting revokes a V2 grant only.
 */
class SimklClientTest {
    private val legacyToken = "ab".repeat(32)
    private val app = TrackerApp("test-app", "1.0")

    private fun provider(service: ScriptedService, writeSpacing: Duration = Duration.ZERO, legacyClientId: String? = "v1-client") =
        SimklProvider(service.http(TrackerService.SIMKL, userAgent = "test-app/1.0"), "v2-client", legacyClientId, app, writeSpacing) { 1_900_000_000 }

    private val empty = JsonObject(emptyMap())

    @Test
    fun eachRequestNamesTheRegistrationOfItsToken() = runTest {
        val service = ScriptedService(this) { json("{}") }
        val simkl = provider(service)
        simkl.api(FakeCredentials(TrackerService.SIMKL, token = legacyToken)).get("/sync/activities")
        simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")).get("/sync/activities")
        assertEquals(listOf("v1-client", "v2-client"), service.requests.map { it.url.parameters["client_id"] })
        assertEquals(listOf("v1-client", "v2-client"), service.requests.map { it.headers["simkl-api-key"] })
        assertTrue(simkl.isLegacy(TrackerSession(legacyToken, createdAt = 1)))
        assertFalse(simkl.isLegacy(TrackerSession("simkl_at_abc", createdAt = 1)))
        assertEquals("v2-client", provider(service, legacyClientId = null).clientIdFor(legacyToken), "without a V1 registration")
    }

    @Test
    fun aLegacy401EndsTheSessionWithoutARefreshAndAV2OneRefreshesOnce() = runTest {
        val legacy = ScriptedService(this) { Answer(401) }
        val v1 = FakeCredentials(TrackerService.SIMKL, token = legacyToken)
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(legacy).api(v1).get("/users/settings") }.permanent)
        assertEquals(0, v1.refreshes)
        assertTrue(v1.invalidated)
        assertEquals(1, legacy.requests.size)

        val v2Service = ScriptedService(this) { request -> if (request.headers["Authorization"] == "Bearer simkl_at_1") Answer(401) else json("{}") }
        val v2 = FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1", refreshed = "simkl_at_2")
        provider(v2Service).api(v2).get("/users/settings")
        assertEquals(1, v2.refreshes)
        assertFalse(v2.invalidated)

        val stillRefused = FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1", refreshed = "simkl_at_2")
        assertTrue(assertFailsWith<TrackerException.Auth> { provider(ScriptedService(this) { Answer(401) }).api(stillRefused).get("/x") }.permanent)
        assertTrue(stillRefused.invalidated, "a second 401 after a fresh token ends the session")
    }

    @Test
    fun eachRefusalHoldsTheAccountsRequestsForItsWait() = runTest {
        class Refusal(val name: String, val answer: Answer, val holdSeconds: Long)
        val refusals = listOf(
            // The per-second rate: its Retry-After carries the daily reset and is ignored.
            Refusal("429 rate_limit", Answer(429, """{"error":"rate_limit"}""", mapOf("Retry-After" to "40000")), 2),
            Refusal("429 user_limit_exceeded", Answer(429, """{"error":"user_limit_exceeded"}""", mapOf("Retry-After" to "120")), 120),
            Refusal("429 app_limit_exceeded without Retry-After", Answer(429, """{"error":"app_limit_exceeded"}"""), 3600),
            Refusal("429 of an unknown kind", Answer(429, "slow down"), 60),
            Refusal("412 throttle block", Answer(412, """{"error":"client_id_failed"}"""), 300),
            Refusal("400 RATE_LIMIT write lock", Answer(400, """{"error":"RATE_LIMIT"}"""), 5),
        )
        for (refusal in refusals) {
            var refuse = true
            val service = ScriptedService(this) { if (refuse) refusal.answer else json("{}") }
            val api = provider(service).api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
            val refused = assertFailsWith<TrackerException.RateLimited> { api.post("/sync/history", empty) }
            assertEquals(refusal.holdSeconds, refused.retryAfterSeconds, refusal.name)
            assertTrue(isTransientTrackerFailure(refused))

            refuse = false
            advanceTimeBy(refusal.holdSeconds.seconds - 1.milliseconds)
            assertEquals(1, assertFailsWith<TrackerException.RateLimited> { api.get("/users/settings") }.retryAfterSeconds, refusal.name)
            assertEquals(1, service.requests.size, "held requests never reach Simkl (${refusal.name})")

            advanceTimeBy(1.milliseconds)
            api.post("/sync/history", empty)
            assertEquals(2, service.requests.size, refusal.name)
        }
    }

    /** Hours of a daily quota's wait pass while the device sleeps and its monotonic clock stands still. */
    @Test
    fun aHoldEndsByTheTimeOfDay() = runTest {
        suspend fun answersAfter(shift: Duration): Boolean {
            var refuse = true
            val service = ScriptedService(this) {
                if (refuse) Answer(429, """{"error":"user_limit_exceeded"}""", mapOf("Retry-After" to "36000")) else json("{}")
            }
            val api = provider(service).api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
            assertFailsWith<TrackerException.RateLimited> { api.get("/sync/activities") }
            refuse = false
            service.clockShift = shift
            return try {
                api.get("/sync/activities")
                true
            } catch (_: TrackerException.RateLimited) {
                false
            }
        }
        assertFalse(answersAfter(9.hours))
        assertTrue(answersAfter(10.hours))
        assertTrue(answersAfter(-(1.hours)), "a clock set back can't hold for longer than the service asked")
    }

    @Test
    fun oneAccountsRefusalHoldsEveryAccountOfTheProvider() = runTest {
        val service = ScriptedService(this) { json("""{"error":"rate_limit"}""", 429) }
        val simkl = provider(service)
        assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")).get("/a") }
        assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_2")).get("/b") }
        assertEquals(1, service.requests.size)
    }

    /** One user's spent day is that user's: other accounts, the edge-cached records and `/redirect` aren't in it. */
    @Test
    fun aSpentDailyQuotaHoldsOnlyWhatItCovers() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.headers["Authorization"] == "Bearer simkl_at_1" && request.path != "/redirect") {
                Answer(429, """{"error":"user_limit_exceeded"}""", mapOf("Retry-After" to "3600"))
            } else {
                json("{}")
            }
        }
        val simkl = provider(service)
        val spent = simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        assertFailsWith<TrackerException.RateLimited> { spent.get("/users/settings") }
        assertFailsWith<TrackerException.RateLimited> { spent.post("/sync/history", empty) }
        assertEquals(1, service.requests.size)

        simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_2")).get("/users/settings")
        spent.record("/movies/53536")
        spent.record("/tv/episodes/17465")
        spent.redirect("to=simkl&imdb=tt0111161")
        assertEquals(5, service.requests.size)
    }

    /** A throttle block ends; a client id Simkl doesn't take never does, and waiting on it forever would hide why. */
    @Test
    fun aClientIdRefusedAgainAndAgainIsAnErrorAndNotAWait() = runTest {
        var refuse = true
        val logger = RecordingLogger()
        val service = ScriptedService(this) { if (refuse) Answer(412, """{"error":"client_id_failed"}""") else json("{}") }
        val simkl = SimklProvider(service.http(TrackerService.SIMKL, logger = logger), "v2-client", "v1-client", app, Duration.ZERO) { 1_900_000_000 }
        val api = simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        val hold = 5.minutes + 1.milliseconds
        repeat(2) {
            assertFailsWith<TrackerException.RateLimited> { api.get("/users/settings") }
            assertFailsWith<TrackerException.RateLimited> { api.get("/users/settings") }
            advanceTimeBy(hold)
        }
        assertEquals(412, assertFailsWith<TrackerException.Api> { api.get("/users/settings") }.status)
        assertEquals(412, assertFailsWith<TrackerException.Api> { api.get("/users/settings") }.status)
        assertEquals(3, service.requests.size, "held in between, and after")
        assertEquals(1, logger.lines.count { it.startsWith("ERROR") })

        // The other registration has its own count, and one answered request clears this one's.
        assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = legacyToken)).get("/users/settings") }
        advanceTimeBy(hold)
        refuse = false
        api.get("/users/settings")
        refuse = true
        assertFailsWith<TrackerException.RateLimited> { api.get("/users/settings") }
    }

    @Test
    fun anyOther400IsAPlainFailureAndHoldsNothing() = runTest {
        val service = ScriptedService(this) { json("""{"error":"bad_request"}""", 400) }
        val api = provider(service).api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        repeat(2) { assertEquals(400, assertFailsWith<TrackerException.Api> { api.post("/sync/history", empty) }.status) }
        assertEquals(2, service.requests.size)
    }

    @Test
    fun theDataHostStaysOutsideAHold() = runTest {
        val service = ScriptedService(this) { request -> if (request.url.host == "data.simkl.in") json("[]") else json("""{"error":"rate_limit"}""", 429) }
        val simkl = provider(service)
        assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")).get("/users/settings") }
        assertIs<JsonArray>(simkl.publicData("/discover/trending/movies/week_100.json"))
        assertEquals(listOf("api.simkl.com", "data.simkl.in"), service.requests.map { it.url.host })
        assertEquals(null, service.requests[1].headers["Authorization"])
    }

    @Test
    fun writesGoOneAtATimeASecondAfterTheLastFinishedAndReadsAreNotPaced() = runTest {
        val firstWrite = CompletableDeferred<Unit>()
        val started = mutableListOf<Pair<String, Long>>()
        val service = ScriptedService(this) { request ->
            started += "${request.method} ${request.path}" to testScheduler.currentTime
            if (request.path == "/sync/history") firstWrite.await()
            json("{}")
        }
        val api = provider(service, writeSpacing = 1.seconds).api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1"))
        val done = mutableListOf<String>()
        launch { api.post("/sync/history", empty); done += "history" }
        launch { api.post("/sync/history/remove", empty); done += "remove" }
        launch { api.post("/sync/ratings", empty); done += "ratings" }
        launch { api.get("/users/settings"); done += "settings" }
        runCurrent()
        assertEquals(setOf("POST /sync/history", "GET /users/settings"), started.map { it.first }.toSet(), "a read goes out beside the first write")

        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(listOf("POST /sync/history"), started.map { it.first }.filter { it.startsWith("POST") }, "the next write waits for the running one")

        val finished = testScheduler.currentTime
        firstWrite.complete(Unit)
        advanceTimeBy(10.seconds)
        runCurrent()
        val writes = started.filter { it.first.startsWith("POST") }
        assertEquals(listOf("POST /sync/history", "POST /sync/history/remove", "POST /sync/ratings"), writes.map { it.first })
        assertEquals(listOf(finished + 1000, finished + 2000), writes.drop(1).map { it.second })
        assertEquals(setOf("history", "remove", "ratings", "settings"), done.toSet())
    }

    @Test
    fun revokingEndsAV2GrantByItsRefreshTokenAndLeavesALegacySessionAlone() = runTest {
        val service = ScriptedService(this) { Answer(200) }
        provider(service).revoke(TrackerSession("simkl_at_old", "simkl_rt_old", 1, null, 1))
        val revoke = service.requests.single()
        assertEquals("https://api.simkl.com/oauth2/revoke", revoke.url.toString())
        assertEquals(mapOf("client_id" to "v2-client", "token" to "simkl_rt_old"), revoke.form())

        provider(ScriptedService(this) { error("legacy sessions have nothing to revoke") }).revoke(TrackerSession(legacyToken, createdAt = 1))
        // A failed revoke is swallowed.
        provider(ScriptedService(this) { throw IOException("offline") }).revoke(TrackerSession("simkl_at_old", "simkl_rt_old", 1, null, 1))
    }

    @Test
    fun theAccountLookupReadsTheNameAndTheAccountIdWithTheTokensRegistration() = runTest {
        val service = ScriptedService(this) { json("""{"user":{"name":"carol"},"account":{"id":7,"type":"free"}}""") }
        val simkl = provider(service)
        assertEquals(SignedInAccount("carol", "7"), simkl.signIn.account(TrackerSession("simkl_at_old", "simkl_rt", 2, null, 1)))
        assertEquals(SignedInAccount("carol", "7"), simkl.signIn.account(TrackerSession(legacyToken, createdAt = 1)))
        assertEquals(listOf("Bearer simkl_at_old", "Bearer $legacyToken"), service.requests.map { it.headers["Authorization"] })
        assertEquals(listOf("v2-client", "v1-client"), service.requests.map { it.url.parameters["client_id"] })
        assertNull(provider(ScriptedService(this) { Answer(401) }).signIn.account(TrackerSession("simkl_at_old", createdAt = 1)))
    }

    /** An app tells a re-sign-in from an account switch by the id: a missing one must read as missing. */
    @Test
    fun aNullOrBlankAccountIdIsNoId() = runTest {
        suspend fun account(answer: String) = provider(ScriptedService(this) { json(answer) }).signIn.account(TrackerSession("simkl_at_1", createdAt = 1))
        assertEquals(SignedInAccount("carol", null), account("""{"user":{"name":"carol"},"account":{"id":null}}"""))
        assertEquals(SignedInAccount("carol", null), account("""{"user":{"name":"carol"},"account":{"id":" "}}"""))
        assertEquals(SignedInAccount(null, "abc"), account("""{"user":{},"account":{"id":"abc"}}"""))
        assertNull(account("""{"user":{},"account":{"id":null}}"""))
        assertNull(account("""{"user":{"name":""}}"""))
    }

    @Test
    fun theCodeRequestNamesTheAppAndPromisesNoPrefill() = runTest {
        val service = ScriptedService(this) { json("""{"device_code":"dev-code","user_code":"BDWP-HQPK","verification_uri":"https://simkl.com/pin"}""") }
        val grant = provider(service).signIn.requestCode()
        assertEquals(null, grant.verificationUrlComplete, "Simkl's pin page ignores ?user_code=")
        assertEquals("test-app/1.0", service.requests.single().headers["User-Agent"])
    }

    @Test
    fun aRefusedGrantOrRegistrationFailsTheSignInByName() = runTest {
        val code = DeviceCodeGrant("dev-code", "BDWP-HQPK", "https://simkl.com/pin", null, 900, 5)
        val readOnly = json("""{"access_token":"simkl_at_new","refresh_token":"simkl_rt","expires_in":604800,"scope":"media:read"}""")
        val signIn = provider(ScriptedService(this) { readOnly }).signIn
        val token = assertIs<DevicePoll.Success>(signIn.probe(code)).token
        assertEquals("simkl: sign-in failed, read-only grant", assertFailsWith<TrackerException.SignIn> { signIn.session(token) }.message)
        assertFailsWith<TrackerException.SignIn> { provider(ScriptedService(this) { json("""{"error":"invalid_client"}""", 401) }).signIn.probe(code) }
        assertIs<DevicePoll.SlowDown>(provider(ScriptedService(this) { throw IOException("offline") }).signIn.probe(code))
    }

    /** The registration's spent day covers sign-in, the account lookup, refresh and revoke too. */
    @Test
    fun aHoldKeepsSignInRefreshTheAccountAndRevokeOffSimkl() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.url.host == "data.simkl.in") json("[]") else Answer(429, """{"error":"app_limit_exceeded"}""", mapOf("Retry-After" to "120"))
        }
        val simkl = provider(service)
        val session = TrackerSession("simkl_at_1", "simkl_rt_1", 2_000_000_000, null, 1)
        assertEquals(120, assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")).get("/users/settings") }.retryAfterSeconds)

        assertFailsWith<TrackerException.RateLimited> { simkl.signIn.requestCode() }
        val poll = assertIs<DevicePoll.SlowDown>(simkl.signIn.probe(DeviceCodeGrant("dc", "UC", "https://simkl.com/pin", null, 900, 5)))
        assertEquals(120.seconds, poll.retryAfter)
        assertNull(simkl.signIn.account(session))
        assertFailsWith<TrackerException.RateLimited> { simkl.refresher.refresh(session) }
        simkl.revoke(session)
        assertEquals(1, service.requests.size, "held requests never reach Simkl")

        simkl.publicData("/discover/trending/movies/week_100.json")
        assertEquals("data.simkl.in", service.requests.last().url.host, "the CDN isn't held")

        // A refused poll waits the refusal's hold.
        val polled = ScriptedService(this) { Answer(429, """{"error":"authorization_pending"}""", mapOf("Retry-After" to "30")) }
        assertEquals(30.seconds, assertIs<DevicePoll.SlowDown>(provider(polled).signIn.probe(DeviceCodeGrant("dc", "UC", "https://simkl.com/pin", null, 900, 5))).retryAfter)
    }

    /** The hold is checked right before sending: a refusal while a request waited for its token holds that one too. */
    @Test
    fun aHoldInstalledWhileARequestAwaitsItsTokenStopsIt() = runTest {
        val release = CompletableDeferred<Unit>()
        val slow = object : TrackerCredentials {
            override val service: TrackerService get() = TrackerService.SIMKL

            override suspend fun accessToken(): String {
                release.await()
                return "simkl_at_1"
            }

            override suspend fun refreshAfterUnauthorized(rejected: String): String = error("no refresh expected")

            override suspend fun invalidate(rejected: String) = Unit
        }
        val service = ScriptedService(this) { request -> if (request.path == "/sync/history") json("""{"error":"rate_limit"}""", 429) else json("{}") }
        val simkl = provider(service)
        val waiting = async { runCatching { simkl.api(slow).get("/users/settings") } }
        runCurrent()
        assertFailsWith<TrackerException.RateLimited> { simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_2")).post("/sync/history", empty) }
        release.complete(Unit)
        assertIs<TrackerException.RateLimited>(waiting.await().exceptionOrNull())
        assertEquals(listOf("/sync/history"), service.requests.map { it.path })
    }

    /** Only a refusal's status gets its body read: an answer the caller reads as an array logs nothing unreadable. */
    @Test
    fun anAnswerThatIsNoRefusalIsLeftToTheCallerToRead() = runTest {
        val logger = RecordingLogger()
        val service = ScriptedService(this) { json("""[{"show":{"title":"x"}}]""") }
        val simkl = SimklProvider(service.http(TrackerService.SIMKL, logger = logger), "v2-client", null, app, Duration.ZERO) { 1_900_000_000 }
        simkl.api(FakeCredentials(TrackerService.SIMKL, token = "simkl_at_1")).get("/sync/all-items/shows/plantowatch")
        assertEquals(emptyList(), logger.lines.filter { it.startsWith("WARN") || it.startsWith("ERROR") })
    }
}
