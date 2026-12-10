package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.SignedInAccount
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.ApiResponse
import dev.edde746.trackers.SimklApiClient
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.TrackerSignIn
import dev.edde746.trackers.catalog.TrackerCatalogProvider
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.TokenAnswers
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.apiPath
import dev.edde746.trackers.client.apiQuery
import dev.edde746.trackers.client.toApiResponse
import dev.edde746.trackers.client.imdbId
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsProvider
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Simkl: device-code sign-in direct with Simkl, live scrobble, watched history, ratings, and the
 * plan-to-watch list as a catalog row.
 *
 * Sign-in is Simkl's AUTH V2 (released 2026-09-18; api.simkl.org/authentication), not the V1 PIN flow: a new
 * registration only works on the `/oauth2/` endpoints, and V1 retires around April 2027. V2 is standard RFC 8628 with
 * the scope asked for explicitly (read-only otherwise), 7-day access tokens and a sliding, non-rotating 180-day refresh
 * token. Each sign-in is its own grant, so two devices never refresh each other's token away.
 *
 * Sessions signed in before AUTH V2 keep their V1 token, which never expires, can't be refreshed or revoked, and only
 * works with the V1 registration ([legacyClientId]): every request names the registration matching its token
 * (AUTH V2 tokens start with `simkl_at_`, [isV2AccessToken]). They keep working until Simkl retires V1; [isLegacy]
 * tells the app to offer a new sign-in.
 *
 * Simkl's refusals hold every request of this provider to the API host (all its accounts, sign-in, token refresh and
 * revoke included) until their wait is over, and its writes go one at a time, [writeSpacing] apart: Simkl takes one
 * POST a second and extends a block on every overage (api.simkl.org/resources/rate-limits). A held device-code poll
 * answers [DevicePoll.SlowDown] with the hold's wait; a held revoke is skipped. The data host ([publicData]) is a CDN
 * outside those limits.
 *
 * @param clientId the app's Simkl V2 registration (public by design, api.simkl.org/guides/migrating-v1-to-v2).
 * @param legacyClientId the app's V1 registration, for sessions from before AUTH V2; `null` when it has none.
 */
public class SimklProvider internal constructor(
    private val http: TrackerHttp,
    private val clientId: String,
    private val legacyClientId: String?,
    private val app: TrackerApp,
    writeSpacing: Duration,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider, TrackerCatalogProvider, TrackerRatingsProvider {
    public constructor(setup: TrackerSetup, clientId: String, legacyClientId: String? = null) : this(
        setup.http(TrackerService.SIMKL),
        clientId,
        legacyClientId,
        setup.app,
        SimklGate.WRITE_SPACING,
        { Clock.System.now().epochSeconds },
    )

    /** Simkl's refusals and write pacing, shared by every account's calls through this provider. */
    private val gate = SimklGate(http, writeSpacing)

    override val service: TrackerService get() = TrackerService.SIMKL

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        /**
         * api.simkl.org/api-reference/oauth2-device, step 1. Simkl's pin page ignores `?user_code=`: no prefill.
         *
         * @throws TrackerException.RateLimited while Simkl's refusal holds requests.
         */
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = gate.send {
                http.send(
                    HttpMethod.Post,
                    "$API/oauth2/device",
                    body = TrackerHttp.Body.Form(listOf("client_id" to clientId, "scope" to SCOPE)),
                    timeout = TrackerHttp.AUTH_TIMEOUT,
                )
            }
            return TokenAnswers.deviceCodeGrant(service, response, VERIFICATION_URL, DEFAULT_EXPIRES_IN, prefill = false)
        }

        /**
         * RFC 8628 errors in a 400 body. Simkl records no denial (a declined code stays `authorization_pending` until
         * it expires), and `invalid_client` means the registration isn't a V2 one: polling can't fix that. A held or
         * refused poll waits out the hold.
         */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                gate.send {
                    http.send(
                        HttpMethod.Post,
                        "$API/oauth2/token",
                        body = TrackerHttp.Body.Form(
                            listOf("grant_type" to TokenAnswers.DEVICE_CODE_GRANT, "client_id" to clientId, "device_code" to grant.deviceCode),
                        ),
                        timeout = TrackerHttp.AUTH_TIMEOUT,
                    )
                }
            } catch (e: TrackerException.Network) {
                return DevicePoll.SlowDown()
            } catch (e: TrackerException.RateLimited) {
                return DevicePoll.SlowDown(e.retryAfterSeconds?.seconds)
            }
            if (response.status == 401 || response.fields()["error"].string == "invalid_client") {
                throw TrackerException.SignIn(service, "client not enabled for OAuth 2.0 (HTTP ${response.status})")
            }
            return TokenAnswers.devicePoll(http, response)
        }

        override suspend fun session(token: JsonObject): TrackerSession {
            // An unrecognised scope is silently downgraded to read-only (api.simkl.org/api-reference/oauth2-scopes):
            // such a grant would fail at the first scrobble, so it fails here instead.
            val scope = token["scope"].string
            if (scope != null && WRITE_SCOPE !in scope.split(' ')) throw TrackerException.SignIn(service, "read-only grant")
            val session = TokenAnswers.signInSession(service, token, nowEpochSeconds())
            val username = TokenAnswers.username(http, url(session.accessToken, "/users/settings"), session.accessToken, headers(session.accessToken), through = gate::send) {
                it.obj?.get("user").obj?.get("name").string
            }
            return session.copy(username = username)
        }

        /**
         * `GET /users/settings`: the display name and the account's id (a number or a string); a null or blank one is
         * absent, and an answer naming neither is `null`.
         */
        override suspend fun account(session: TrackerSession): SignedInAccount? =
            TokenAnswers.lookup(http, url(session.accessToken, "/users/settings"), session.accessToken, headers(session.accessToken), through = gate::send) { settings ->
                val name = settings.obj?.get("user").obj?.get("name").string?.takeIf { it.isNotBlank() }
                val id = (settings.obj?.get("account").obj?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (name == null && id == null) null else SignedInAccount(name, id)
            }
    }

    /** api.simkl.org/api-reference/oauth2-tokens: the refresh token comes back unchanged, its 180 days renewed. */
    override val refresher: TokenRefresher = TokenRefresher { session ->
        val refreshToken = session.refreshToken?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.Auth(service, "missing refresh token", permanent = true)
        val response = gate.send {
            http.send(
                HttpMethod.Post,
                "$API/oauth2/token",
                body = TrackerHttp.Body.Form(listOf("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken)),
                timeout = TrackerHttp.REFRESH_TIMEOUT,
            )
        }
        if (response.status != 200) throw TokenAnswers.refreshFailure(http, response.status)
        TokenAnswers.session(
            service,
            response.fields(),
            nowEpochSeconds(),
            refreshable = true,
            keepRefreshToken = refreshToken,
            username = session.username,
        )
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = SimklTracker(api(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = SimklCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = SimklRatings(api(credentials))

    /** The account's own Simkl requests ([SimklApiClient]); the data host is [publicData]. */
    public fun client(credentials: TrackerCredentials): SimklApiClient = SimklAccountClient(api(credentials))

    /**
     * api.simkl.org/api-reference/simkl/oauth2-revoke: either token ends a V2 grant; it always answers 200. AUTH V1 has
     * no revocation, so a legacy session is only forgotten.
     */
    override suspend fun revoke(session: TrackerSession) {
        if (!isV2AccessToken(session.accessToken)) return
        TokenAnswers.revokeQuietly(http) {
            gate.send {
                http.send(
                    HttpMethod.Post,
                    "$API/oauth2/revoke",
                    body = TrackerHttp.Body.Form(listOf("client_id" to clientId, "token" to (session.refreshToken ?: session.accessToken))),
                    timeout = TrackerHttp.REVOKE_TIMEOUT,
                )
            }
        }
    }

    override fun isLegacy(session: TrackerSession): Boolean = !isV2AccessToken(session.accessToken)

    /**
     * A public file of Simkl's data host (`data.simkl.in`, a CDN; `/discover/trending/movies/week_100.json`): asked
     * without a token, and neither held nor paced with the API's requests.
     *
     * @throws TrackerException.Api when it answers other than 2xx or not JSON.
     */
    public suspend fun publicData(path: String): JsonElement {
        val clientId = clientIdFor(null)
        val response = http.send(HttpMethod.Get, SimklApi.url(clientId, app, path, base = DATA), mapOf(API_KEY_HEADER to clientId))
        if (!response.isSuccess) throw http.failure(response)
        return response.json()
    }

    internal fun api(credentials: TrackerCredentials) = SimklApi(http, credentials, gate, ::clientIdFor, app)

    /** The registration [accessToken] belongs to: V2 for a V2 token (or none), the legacy one otherwise. */
    internal fun clientIdFor(accessToken: String?): String =
        if (accessToken == null || isV2AccessToken(accessToken)) clientId else legacyClientId ?: clientId

    private fun headers(accessToken: String): Map<String, String> = mapOf(API_KEY_HEADER to clientIdFor(accessToken))

    private fun url(accessToken: String, path: String): String = SimklApi.url(clientIdFor(accessToken), app, path)

    public companion object {
        internal const val API = "https://api.simkl.com"
        internal const val DATA = "https://data.simkl.in"
        internal const val SCOPE = "media:read media:write"
        internal const val WRITE_SCOPE = "media:write"
        internal const val VERIFICATION_URL = "https://simkl.com/pin"
        internal const val API_KEY_HEADER = "simkl-api-key"
        private const val DEFAULT_EXPIRES_IN = 900L

        /** AUTH V2 access tokens carry this prefix; V1 tokens are 64 hex characters. */
        private const val V2_TOKEN_PREFIX = "simkl_at_"

        /** Whether [token] is an AUTH V2 access token; any other is a V1 (legacy) one. */
        public fun isV2AccessToken(token: String): Boolean = token.startsWith(V2_TOKEN_PREFIX)
    }
}

/**
 * Simkl's limits for one provider: when Simkl refuses a request (rate limit, daily quota, throttling block, per-user
 * write lock), every request to the API host fails fast with [TrackerException.RateLimited] until the refusal's hold
 * ends, so a refusal is never answered with more traffic; holds only extend. Writes go one at a time, each starting
 * [writeSpacing] after the last one finished; reads aren't paced. The data host is neither held nor paced. Safe from
 * any thread.
 *
 * The refusals, by their body (api.simkl.org/resources/rate-limits, "Limit signals"): a `429 rate_limit` is the
 * per-second rate and clears in about a second (its `Retry-After` is the daily reset's, not its own); a daily quota's
 * `429` (`user_limit_exceeded`, `app_limit_exceeded`) waits its `Retry-After`; a `412` is the throttling block POST
 * overages start and extend; a `400 RATE_LIMIT` is the 20-second per-user write lock, which clears once the write
 * before it ends.
 */
internal class SimklGate(private val http: TrackerHttp, private val writeSpacing: Duration) {
    private val holdUntil = MutableStateFlow<ComparableTimeMark?>(null)
    private val writes = Mutex()
    private var lastWriteEnded: ComparableTimeMark? = null

    /** @throws TrackerException.RateLimited while a refusal holds requests. */
    fun throwIfHeld() {
        val remaining = -(holdUntil.value ?: return).elapsedNow()
        if (remaining.isPositive()) throw TrackerException.RateLimited(TrackerService.SIMKL, ceilSeconds(remaining))
    }

    /**
     * Sends one API-host [request] under the hold: while one holds, it fails with [TrackerException.RateLimited]
     * unsent, checked right before sending (after any token lookup); a refusal in its answer installs a hold and
     * fails it the same way. [request] must send without suspending first.
     */
    suspend fun send(request: suspend () -> TrackerHttp.Response): TrackerHttp.Response {
        throwIfHeld()
        return request().also(::throwIfRefused)
    }

    /** Holds requests and throws when [response] is one of Simkl's refusals; anything else passes unread. */
    private fun throwIfRefused(response: TrackerHttp.Response) {
        // The status says whether it can be a refusal; only then is the body read for which one.
        val (label, hold) = when (response.status) {
            429 -> when (response.fields()["error"].string) {
                "rate_limit" -> "per-second rate limit" to BURST_HOLD
                "user_limit_exceeded" -> "daily user quota" to (retryAfter(response) ?: DAILY_QUOTA_HOLD)
                "app_limit_exceeded" -> "daily app quota" to (retryAfter(response) ?: DAILY_QUOTA_HOLD)
                else -> "rate limit" to (retryAfter(response) ?: UNKNOWN_LIMIT_HOLD)
            }
            412 -> "throttle block" to THROTTLE_BLOCK_HOLD
            400 -> if (response.fields()["error"].string == "RATE_LIMIT") "per-user write lock" to WRITE_LOCK_HOLD else return
            else -> return
        }
        val until = http.timeSource.markNow() + hold
        holdUntil.update { current -> if (current == null || until > current) until else current }
        http.log.w { "simkl: refused (HTTP ${response.status}, $label); holding requests for ${ceilSeconds(hold)} s" }
        throw TrackerException.RateLimited(TrackerService.SIMKL, ceilSeconds(hold))
    }

    /** Runs the write [block] after the one before it, [writeSpacing] after that one finished. */
    suspend fun <T> write(block: suspend () -> T): T = writes.withLock {
        lastWriteEnded?.let { ended ->
            val wait = writeSpacing - ended.elapsedNow()
            if (wait.isPositive()) delay(wait)
        }
        try {
            block()
        } finally {
            lastWriteEnded = http.timeSource.markNow()
        }
    }

    private fun retryAfter(response: TrackerHttp.Response): Duration? =
        TrackerHttp.retryAfterSeconds(response.headers)?.takeIf { it > 0 }?.seconds

    companion object {
        val WRITE_SPACING: Duration = 1.seconds
        val BURST_HOLD: Duration = 2.seconds
        val DAILY_QUOTA_HOLD: Duration = 1.hours
        val UNKNOWN_LIMIT_HOLD: Duration = 60.seconds
        val THROTTLE_BLOCK_HOLD: Duration = 5.minutes
        val WRITE_LOCK_HOLD: Duration = 5.seconds

        private fun ceilSeconds(duration: Duration): Long = (duration.inWholeMilliseconds + 999) / 1000
    }
}

/**
 * The account's Simkl calls. Every request carries the app's identity as `client_id`, `app-name` and `app-version`
 * parameters and the `simkl-api-key` header (api.simkl.org/conventions/headers), the registration matching the token it
 * sends. A V2 client reaches nothing user-scoped without the account's token, `/redirect` included
 * (api.simkl.org/api-reference/auth-v2), while the cached catalog records go without one ([record]). Any 2xx is success.
 *
 * A 401 on a legacy token ends the session (V1 tokens never expire: the user revoked access). On a V2 token it refreshes
 * once for every caller at a time and retries once; a second 401 ends the session.
 */
internal class SimklApi(
    private val http: TrackerHttp,
    private val credentials: TrackerCredentials,
    private val gate: SimklGate,
    private val clientIdFor: (String?) -> String,
    private val app: TrackerApp,
) {
    init {
        http.requireAccount(credentials)
    }

    val log get() = http.log

    suspend fun get(path: String, query: String = ""): TrackerHttp.Response = main(HttpMethod.Get, path, query, null)

    suspend fun post(path: String, body: JsonObject, accept: (Int) -> Boolean = { TrackerHttp.isOk(it) }): TrackerHttp.Response =
        gate.write { main(HttpMethod.Post, path, "", TrackerHttp.Body.Json(body), accept) }

    /** Any account call: a read goes straight under the hold, a write also waits its turn in the write pacing. */
    suspend fun call(method: HttpMethod, path: String, query: String, body: TrackerHttp.Body?): TrackerHttp.Response =
        if (method == HttpMethod.Get) main(method, path, query, body) else gate.write { main(method, path, query, body) }

    /**
     * A catalog record (`/movies/{id}`, `/tv/{id}`, `/anime/{id}`) without the account's token: those are served from
     * Cloudflare's edge, which an `Authorization` header bypasses (api.simkl.org/conventions/headers).
     */
    suspend fun record(path: String): TrackerHttp.Response {
        val clientId = clientIdFor(null)
        val response = gate.send { http.send(HttpMethod.Get, url(clientId, app, path), mapOf(SimklProvider.API_KEY_HEADER to clientId)) }
        if (!TrackerHttp.isOk(response.status)) throw http.failure(response)
        return response
    }

    /**
     * `GET /redirect` (api.simkl.org/api-reference/simkl/redirect) for [query]: the `Location` it answers, read without
     * following it, as Simkl asks (the page it points at holds no API data); `null` when it answered without one.
     */
    suspend fun redirect(query: String): String? {
        val response = main(HttpMethod.Get, "/redirect", query, null, accept = { TrackerHttp.isOk(it) || it in 300..399 }, followRedirects = false)
        return if (response.status in 300..399) response.headers[HttpHeaders.Location] else null
    }

    private suspend fun main(
        method: HttpMethod,
        path: String,
        query: String,
        body: TrackerHttp.Body?,
        accept: (Int) -> Boolean = { TrackerHttp.isOk(it) },
        followRedirects: Boolean = true,
    ): TrackerHttp.Response {
        gate.throwIfHeld()
        val token = credentials.accessToken()
        var response = send(method, path, query, body, token, followRedirects)
        if (response.status == 401) {
            if (!SimklProvider.isV2AccessToken(token)) unauthorized(token)
            val fresh = credentials.refreshAfterUnauthorized(token)
            response = send(method, path, query, body, fresh, followRedirects)
            if (response.status == 401) unauthorized(fresh)
        }
        if (accept(response.status)) return response
        throw http.failure(response)
    }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        query: String,
        body: TrackerHttp.Body?,
        token: String,
        followRedirects: Boolean,
    ): TrackerHttp.Response {
        val clientId = clientIdFor(token)
        return gate.send {
            http.send(
                method,
                url(clientId, app, path, query),
                mapOf(SimklProvider.API_KEY_HEADER to clientId),
                body,
                bearer = token,
                followRedirects = followRedirects,
            )
        }
    }

    private suspend fun unauthorized(token: String): Nothing {
        log.w { "simkl: session refused (401), signing the account out" }
        credentials.invalidate(token)
        throw TrackerException.Auth(TrackerService.SIMKL, "session refused", 401, permanent = true)
    }

    companion object {
        /** A Simkl URL carrying the app's identity, [query] (already encoded) appended. */
        fun url(clientId: String, app: TrackerApp, path: String, query: String = "", base: String = SimklProvider.API): String =
            base + path + "?client_id=${clientId.encodeURLParameter()}" +
                "&app-name=${app.name.encodeURLParameter()}&app-version=${app.version.encodeURLParameter()}" +
                if (query.isEmpty()) "" else "&$query"
    }
}

/** [SimklApiClient] over the account's [api]: the provider's hold and write pacing, the token's registration. */
internal class SimklAccountClient(private val api: SimklApi) : SimklApiClient {
    override val service: TrackerService get() = TrackerService.SIMKL

    override suspend fun get(path: String, query: String): ApiResponse = request(HttpMethod.Get, path, query, null)

    override suspend fun post(path: String, body: ApiBody?, query: String): ApiResponse = request(HttpMethod.Post, path, query, body)

    override suspend fun put(path: String, body: ApiBody?, query: String): ApiResponse = request(HttpMethod.Put, path, query, body)

    override suspend fun delete(path: String, query: String): ApiResponse = request(HttpMethod.Delete, path, query, null)

    override suspend fun record(path: String): ApiResponse = api.record(apiPath(path)).toApiResponse()

    override suspend fun redirect(query: String): String? = api.redirect(apiQuery(query))

    private suspend fun request(method: HttpMethod, path: String, query: String, body: ApiBody?): ApiResponse =
        api.call(method, apiPath(path), apiQuery(query), body?.body).toApiResponse()
}

/** Simkl's own id first (the anime mapping's, stricter for anime), then the external ids; `null` if none. */
internal fun simklIds(external: ExternalIds, anime: AnimeIds?): JsonObject? = buildJsonObject {
    anime?.simkl?.let { put("simkl", it) }
    external.tvdb?.let { put("tvdb", it) }
    external.tmdb?.let { put("tmdb", it) }
    external.imdbId?.let { put("imdb", it) }
}.takeIf { it.isNotEmpty() }
