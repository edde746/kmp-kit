package dev.edde746.trackers.simkl

import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.ApiResponse
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.Log
import dev.edde746.trackers.SimklApiClient
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.AccountApiClient
import dev.edde746.trackers.client.Holds
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.apiPath
import dev.edde746.trackers.client.apiQuery
import dev.edde746.trackers.client.imdbId
import dev.edde746.trackers.client.string
import dev.edde746.trackers.client.toApiResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Simkl's limits for one provider's requests to the API host: after a refusal, the requests it covers fail fast with
 * [TrackerException.RateLimited] until its hold ends, so a refusal is never answered with more traffic. Safe from any
 * thread.
 *
 * The refusals, by their body (api.simkl.org/resources/rate-limits, "Limit signals"):
 * - `429 rate_limit`, the per-second rate, clears in about a second (its `Retry-After` is the daily reset's), and
 *   `400 RATE_LIMIT`, the 20-second per-user write lock, once the write before it ends; these and an unnamed 429
 *   briefly hold every request.
 * - `429 user_limit_exceeded` is one user's spent day: it holds that account's token for its `Retry-After`.
 *   `429 app_limit_exceeded` is a V1 registration's, and holds that registration. Detail records and `/redirect` don't
 *   count against either.
 * - `412` refuses the registration: a throttling block that POST overages start and extend, or a client id Simkl
 *   doesn't take. It holds that registration; refused again [CLIENT_REFUSALS] times in a row, each after waiting the
 *   hold out, it is no block that passes, and fails as [TrackerException.Api].
 *
 * Writes go one at a time ([write]), each starting [writeSpacing] after the last one finished; reads aren't paced.
 *
 * @param clientId the registration of a request that names none (sign-in, refresh, revoke).
 */
internal class SimklGate(
    private val timeSource: TimeSource.WithComparableMarks,
    clock: Clock,
    private val log: Log,
    private val clientId: String,
    private val writeSpacing: Duration,
) : TrackerHttp.Gate {
    private val holds = Holds(TrackerService.SIMKL, clock)

    /** How often in a row each registration was refused with a 412. */
    private val clientRefusals = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val writes = Mutex()
    private var lastWriteEnded: ComparableTimeMark? = null

    override fun before(request: TrackerHttp.Request, bearer: String?) {
        val registration = registration(request)
        if (holds.holds(client(registration)) && (clientRefusals.value[registration] ?: 0) >= CLIENT_REFUSALS) throw clientRefused()
        holds.check(
            buildList {
                add(EVERY_REQUEST)
                add(client(registration))
                if (!UNCOUNTED.matches(TrackerHttp.pathOf(request.url))) {
                    add(quota(registration))
                    if (bearer != null) add(quota(bearer))
                }
            },
        )
    }

    override fun after(request: TrackerHttp.Request, bearer: String?, response: TrackerHttp.Response) {
        val registration = registration(request)
        if (response.status == 412) return refuseClient(registration)
        if (registration in clientRefusals.value) clientRefusals.update { it - registration }
        // The status says whether it can be a refusal; only then is the body read for which one.
        if (response.status != 429 && response.status != 400) return
        val error = response.fields()["error"].string
        when {
            response.status == 400 -> if (error == "RATE_LIMIT") refuse("per-user write lock", EVERY_REQUEST, WRITE_LOCK_HOLD)
            error == "rate_limit" -> refuse("per-second rate limit", EVERY_REQUEST, BURST_HOLD)
            error == "user_limit_exceeded" -> refuse("daily user quota", quota(bearer ?: registration), retryAfter(response) ?: DAILY_QUOTA_HOLD)
            error == "app_limit_exceeded" -> refuse("daily app quota", quota(registration), retryAfter(response) ?: DAILY_QUOTA_HOLD)
            else -> refuse("rate limit", EVERY_REQUEST, minOf(retryAfter(response) ?: UNNAMED_LIMIT_HOLD, UNNAMED_LIMIT_HOLD))
        }
    }

    private fun refuse(label: String, scope: String, hold: Duration): Nothing {
        holds.extend(scope, hold)
        val seconds = Holds.ceilSeconds(hold)
        log.w { "simkl: refused ($label); holding what it covers for $seconds s" }
        throw TrackerException.RateLimited(TrackerService.SIMKL, seconds)
    }

    private fun refuseClient(registration: String): Nothing {
        val scope = client(registration)
        // A request already out when the hold began isn't refused again.
        if (!holds.holds(scope)) clientRefusals.update { it + (registration to (it[registration] ?: 0) + 1) }
        if ((clientRefusals.value[registration] ?: 0) < CLIENT_REFUSALS) refuse("throttle block or client id", scope, CLIENT_HOLD)
        holds.extend(scope, CLIENT_HOLD)
        log.e { "simkl: the client id is still refused (HTTP 412) after waiting; check the app's registration" }
        throw clientRefused()
    }

    private fun clientRefused() = TrackerException.Api(TrackerService.SIMKL, 412)

    private fun registration(request: TrackerHttp.Request): String = request.headers[SimklProvider.API_KEY_HEADER] ?: clientId

    /** Runs the write [block] after the one before it, [writeSpacing] after that one finished. */
    suspend fun <T> write(block: suspend () -> T): T = writes.withLock {
        lastWriteEnded?.let { ended ->
            val wait = writeSpacing - ended.elapsedNow()
            if (wait.isPositive()) delay(wait)
        }
        try {
            block()
        } finally {
            lastWriteEnded = timeSource.markNow()
        }
    }

    private fun retryAfter(response: TrackerHttp.Response): Duration? =
        TrackerHttp.retryAfterSeconds(response.headers)?.takeIf { it > 0 }?.seconds

    companion object {
        val WRITE_SPACING: Duration = 1.seconds
        val BURST_HOLD: Duration = 2.seconds
        val DAILY_QUOTA_HOLD: Duration = 1.hours
        val UNNAMED_LIMIT_HOLD: Duration = 60.seconds
        val CLIENT_HOLD: Duration = 5.minutes
        val WRITE_LOCK_HOLD: Duration = 5.seconds
        const val CLIENT_REFUSALS = 3

        /** Served from Simkl's edge cache, outside the daily quota ("What does not count"). */
        private val UNCOUNTED = Regex("""/redirect|/(movies|tv|anime)/(episodes/)?\d+""")

        private const val EVERY_REQUEST = "every"

        private fun client(id: String) = "client $id"

        /** The daily quota of an account's token or a registration. */
        private fun quota(holder: String) = "quota $holder"
    }
}

/**
 * The account's Simkl calls. Every request carries the app's identity as `client_id`, `app-name` and `app-version`
 * parameters and the `simkl-api-key` header (api.simkl.org/conventions/headers), the registration matching the token it
 * sends. A V2 client reaches nothing user-scoped without the account's token, `/redirect` included
 * (api.simkl.org/api-reference/auth-v2), while the cached catalog records go without one ([record]).
 *
 * A 401 on a legacy token ends the session (V1 tokens never expire: the user revoked access). On a V2 token it refreshes
 * once and retries once; a second 401 ends the session.
 *
 * @param http the provider's transport, gated by [gate].
 */
internal class SimklApi(
    http: TrackerHttp,
    credentials: TrackerCredentials,
    private val gate: SimklGate,
    private val clientIdFor: (String?) -> String,
    private val app: TrackerApp,
) : AccountApi(http, credentials, SimklProvider.API) {
    /** A read goes straight under the holds; a write also waits its turn in the write pacing. */
    override suspend fun request(method: HttpMethod, path: String, query: String, body: ApiBody?, accept: (Int) -> Boolean): TrackerHttp.Response =
        if (method == HttpMethod.Get) call(method, path, query, body, accept) else gate.write { call(method, path, query, body, accept) }

    /**
     * A catalog record (`/movies/{id}`, `/tv/{id}`, `/anime/{id}`) without the account's token: those are served from
     * Cloudflare's edge, which an `Authorization` header bypasses (api.simkl.org/conventions/headers).
     */
    suspend fun record(path: String): TrackerHttp.Response = http.fetch(identified(HttpMethod.Get, clientIdFor(null), app, path))

    /**
     * `GET /redirect` (api.simkl.org/api-reference/simkl/redirect) for [query]: the `Location` it answers, read without
     * following it, as Simkl asks (the page it points at holds no API data); `null` when it answered without one.
     */
    suspend fun redirect(query: String): String? {
        val response = call(HttpMethod.Get, "/redirect", query, null, { TrackerHttp.isOk(it) || it in 300..399 }, followRedirects = false)
        return if (response.status in 300..399) response.headers[HttpHeaders.Location] else null
    }

    private suspend fun call(
        method: HttpMethod,
        path: String,
        query: String,
        body: ApiBody?,
        accept: (Int) -> Boolean,
        followRedirects: Boolean = true,
    ): TrackerHttp.Response = http.authorized(credentials, TOKENS, accept) { token ->
        identified(method, clientIdFor(token), app, path, query, body, followRedirects = followRedirects)
    }

    companion object {
        private val TOKENS = TrackerHttp.TokenRule(refreshes = SimklProvider::isV2AccessToken, refusedAgainEnds = true)

        /** A request to [base] naming the app and its registration [clientId]; [query] is already encoded. */
        fun identified(
            method: HttpMethod,
            clientId: String,
            app: TrackerApp,
            path: String,
            query: String = "",
            body: ApiBody? = null,
            base: String = SimklProvider.API,
            timeout: Duration = TrackerHttp.REQUEST_TIMEOUT,
            followRedirects: Boolean = true,
        ) = TrackerHttp.Request(
            method,
            base + path + "?client_id=${clientId.encodeURLParameter()}" +
                "&app-name=${app.name.encodeURLParameter()}&app-version=${app.version.encodeURLParameter()}" +
                if (query.isEmpty()) "" else "&$query",
            mapOf(SimklProvider.API_KEY_HEADER to clientId),
            body,
            timeout,
            followRedirects,
        )
    }
}

/** [SimklApiClient] over the account's [api]. */
internal class SimklAccountClient(private val api: SimklApi) : AccountApiClient(api), SimklApiClient {
    override suspend fun record(path: String): ApiResponse = api.record(apiPath(path)).toApiResponse()

    override suspend fun redirect(query: String): String? = api.redirect(apiQuery(query))
}

/**
 * Simkl's own id first (the anime mapping's, stricter for anime), then the external ids; without either, the anime
 * lists' ([simklAnimeIds]). `null` if none.
 */
internal fun simklIds(external: ExternalIds, anime: AnimeIds?): JsonObject? = buildJsonObject {
    anime?.simkl?.let { put("simkl", it) }
    external.tvdb?.let { put("tvdb", it) }
    external.tmdb?.let { put("tmdb", it) }
    external.imdbId?.let { put("imdb", it) }
}.takeIf { it.isNotEmpty() } ?: anime?.let(::simklAnimeIds)

/** The ids of one anime list entry, each naming the same Simkl title; `null` if none. */
internal fun simklAnimeIds(anime: AnimeIds): JsonObject? = buildJsonObject {
    anime.simkl?.let { put("simkl", it) }
    anime.mal?.let { put("mal", it) }
    anime.anilist?.let { put("anilist", it) }
    anime.anidb?.let { put("anidb", it) }
    anime.kitsu?.let { put("kitsu", it) }
}.takeIf { it.isNotEmpty() }
