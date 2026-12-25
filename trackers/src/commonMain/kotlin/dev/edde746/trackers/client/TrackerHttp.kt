package dev.edde746.trackers.client

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.ApiFailureCategory
import dev.edde746.trackers.Log
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerLogger
import dev.edde746.trackers.TrackerService
import io.ktor.client.HttpClient
import kotlinx.coroutines.Job
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The transport every tracker service shares: builds, times and logs one request and turns its failures into
 * [TrackerException]s.
 *
 * Any 2xx is success unless a call says otherwise. A 429 is [TrackerException.RateLimited] with the `Retry-After`
 * seconds; a timeout or transport error is [TrackerException.Network]; any other unaccepted status is
 * [TrackerException.Api]. An accepted answer whose body the call can't read ([Response.json]) is
 * [TrackerException.Api] with [ApiFailureCategory.UNREADABLE], never an empty answer. A body is read as it streams in;
 * one longer than [maxBodyBytes] fails as [TrackerException.Network].
 *
 * Requests go through the app's [http] client as it is configured; a request that must not follow redirects goes
 * through that client's configuration with redirects off: one derived client, made on first use and closed when the
 * app closes [http], so it closes the engine exactly when the app's client would.
 *
 * Logs carry the service, method, path and status only: never a query string, header or body.
 */
internal class TrackerHttp(
    private val http: HttpClient,
    val service: TrackerService,
    val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val maxBodyBytes: Long,
    private val userAgent: String? = null,
    val log: Log = Log(TrackerLogger.NONE),
    private val gate: Gate? = null,
    /** The time of day, for waits that go on while the device sleeps. */
    val clock: Clock = Clock.System,
) {
    private val noRedirects: HttpClient by lazy {
        http.config { followRedirects = false }.also { derived ->
            http.coroutineContext[Job]?.invokeOnCompletion { derived.close() }
        }
    }

    /** This transport with every request passing [gate]. */
    fun gated(gate: Gate): TrackerHttp = TrackerHttp(http, service, timeSource, maxBodyBytes, userAgent, log, gate, clock)

    /** A service's own limits, over every request of a [gated] transport. Called from any thread. */
    interface Gate {
        /** Right before [request] goes out with [bearer]: throws to keep it back. */
        fun before(request: Request, bearer: String?) = Unit

        /** [response] answered [request]: throws to fail it. */
        fun after(request: Request, bearer: String?, response: Response) = Unit
    }

    class Request(
        val method: HttpMethod,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ApiBody? = null,
        val timeout: Duration = REQUEST_TIMEOUT,
        /** Off, a redirect is the answer. */
        val followRedirects: Boolean = true,
    )

    /** What an account's request does when the service refuses its token. */
    class TokenRule(
        val refused: (Response) -> Boolean = { it.status == 401 },
        /** Whether the refused token can be refreshed; one that can't ends the session. */
        val refreshes: (token: String) -> Boolean = { true },
        /** Whether a refusal of the refreshed token ends the session too, rather than being about the request. */
        val refusedAgainEnds: Boolean = false,
    )

    /** One answer to [request] (method and path, for the log) from [service]. */
    class Response(val service: TrackerService, val request: String, val status: Int, val headers: Headers, val text: String, private val log: Log) {
        /** The body as JSON. @throws TrackerException.Api ([ApiFailureCategory.UNREADABLE]) when it is empty or isn't JSON. */
        fun json(): JsonElement = jsonOrNull() ?: throw unreadable("JSON")

        /** The body as JSON, `null` when it is empty or isn't JSON. */
        fun jsonOrNull(): JsonElement? = if (text.isBlank()) null else try {
            lenient.parseToJsonElement(text)
        } catch (_: SerializationException) {
            null
        }

        /** The body as a JSON object. @throws TrackerException.Api ([ApiFailureCategory.UNREADABLE]) when it isn't one. */
        fun jsonObject(): JsonObject = json() as? JsonObject ?: throw unreadable("a JSON object")

        /** The body as a JSON array. @throws TrackerException.Api ([ApiFailureCategory.UNREADABLE]) when it isn't one. */
        fun jsonArray(): JsonArray = json() as? JsonArray ?: throw unreadable("a JSON array")

        /**
         * The body's fields, none when it isn't a JSON object (logged for a 2xx): for a caller that requires each field
         * it reads and fails typed without it (an error body's code, a token or device-code answer).
         */
        fun fields(): JsonObject {
            (jsonOrNull() as? JsonObject)?.let { return it }
            if (isSuccess) logUnreadable("a JSON object")
            return JsonObject(emptyMap())
        }

        /** The failure of an answer whose body isn't [expected] (or lacks what the call reads), logged. */
        fun unreadable(expected: String): TrackerException.Api {
            logUnreadable(expected)
            return TrackerException.Api(service, status, ApiFailureCategory.UNREADABLE)
        }

        private fun logUnreadable(expected: String) {
            log.w { "${service.id} $request: the HTTP $status answer isn't $expected" }
        }

        val isSuccess: Boolean get() = isOk(status)
    }

    /**
     * Sends [request] with [bearer], through the gate where there is one: whatever the service answers.
     *
     * @throws TrackerException.Network when it times out ([RequestTimeout] its cause) or never gets an answer.
     */
    suspend fun send(request: Request, bearer: String? = null): Response {
        gate?.before(request, bearer)
        val name = "${request.method.value} ${pathOf(request.url)}"
        val started = timeSource.markNow()
        val response = try {
            withTimeoutOrNull(request.timeout) { exchange(request, bearer, name) }
                ?: throw TrackerException.Network(service, RequestTimeout(request.timeout))
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException) {
            throw e
        } catch (e: Exception) {
            log.d { "${service.id} $name failed: ${e::class.simpleName}" }
            throw TrackerException.Network(service, e)
        }
        log.d { "${service.id} $name -> ${response.status} (${started.elapsedNow().inWholeMilliseconds} ms)" }
        gate?.after(request, bearer, response)
        return response
    }

    /** [send] of a public [request], without an account: a 2xx answers, anything else throws its [failure]. */
    suspend fun fetch(request: Request): Response = send(request).also { if (!it.isSuccess) throw failure(it) }

    /**
     * One request as the account behind [credentials], built by [request] for the token it goes out with; [rule] says
     * what a refused token means. Answers a status in [accept]; anything else throws.
     *
     * @throws TrackerException.Auth the session is dead or couldn't be refreshed.
     * @throws TrackerException.RateLimited HTTP 429.
     * @throws TrackerException.Api any other status outside [accept].
     * @throws TrackerException.Network a timeout or transport failure.
     */
    suspend fun authorized(
        credentials: TrackerCredentials,
        rule: TokenRule = REFRESH_ONCE,
        accept: (Int) -> Boolean = { isOk(it) },
        request: (token: String) -> Request,
    ): Response {
        var token = credentials.accessToken()
        var response = send(request(token), token)
        var ends = !rule.refreshes(token)
        if (!ends && rule.refused(response)) {
            token = credentials.refreshAfterUnauthorized(token)
            response = send(request(token), token)
            ends = rule.refusedAgainEnds
        }
        if (ends && rule.refused(response)) {
            log.w { "${service.id}: session refused (HTTP ${response.status}), signing the account out" }
            credentials.invalidate(token)
            throw TrackerException.Auth(service, "session refused", response.status, permanent = true)
        }
        if (accept(response.status)) return response
        throw failure(response)
    }

    /**
     * Checks that [credentials] are an account of [service], when a call is bound to them and before any token is asked
     * for: another service's account would send its token here.
     *
     * @throws IllegalArgumentException for another service's account.
     */
    fun requireAccount(credentials: TrackerCredentials) {
        require(credentials.service == service) { "a ${credentials.service.id} account can't be used with ${service.id}" }
    }

    /** The exception for an answer outside what a call accepts. */
    fun failure(response: Response): TrackerException =
        if (response.status == 429) {
            TrackerException.RateLimited(service, retryAfterSeconds(response.headers))
        } else {
            TrackerException.Api(service, response.status)
        }

    private suspend fun exchange(request: Request, bearer: String?, name: String): Response {
        val client = if (request.followRedirects) http else noRedirects
        val answer = client.prepareRequest(request.url) {
            method = request.method
            expectSuccess = false
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            if (userAgent != null) header(HttpHeaders.UserAgent, userAgent)
            for ((header, value) in request.headers) header(header, value)
            if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
            if (request.body != null) setBody(request.body.content)
        }
        return answer.execute { Response(service, name, it.status.value, it.headers, text(it, name), log) }
    }

    /** [answer]'s body; past [maxBodyBytes] a failure naming the request and the cap. */
    private suspend fun text(answer: HttpResponse, name: String): String {
        val body = answer.readBody { it.readUpTo(maxBodyBytes.coerceAtMost(Long.MAX_VALUE - 1) + 1) }
        check(body.size <= maxBodyBytes) { "${service.id} $name answered more than $maxBodyBytes bytes" }
        return body.readString()
    }

    /** The cause of a [TrackerException.Network] for a request that got no answer within its timeout. */
    class RequestTimeout(timeout: Duration) : Exception("no answer within $timeout")

    companion object {
        val REQUEST_TIMEOUT: Duration = 20.seconds
        val AUTH_TIMEOUT: Duration = 15.seconds
        val REFRESH_TIMEOUT: Duration = 15.seconds
        val REVOKE_TIMEOUT: Duration = 10.seconds

        /** A 401 refreshes the token and the request goes once more (Trakt, MDBList, MyAnimeList). */
        val REFRESH_ONCE = TokenRule()

        private val lenient = Json { ignoreUnknownKeys = true; isLenient = true }

        fun isOk(status: Int): Boolean = status in 200..299

        /**
         * `Retry-After` in seconds, up to [MAX_RETRY_AFTER_SECONDS]; the HTTP-date form (unused by these services) and
         * a longer wait (milliseconds or a timestamp sent by mistake) read as absent.
         */
        fun retryAfterSeconds(headers: Headers): Long? =
            headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.takeIf { it in 0..MAX_RETRY_AFTER_SECONDS }

        /** 25 hours: past the longest wait a tracker documents (Simkl's daily quota). */
        const val MAX_RETRY_AFTER_SECONDS = 25L * 60 * 60

        /** The path of [url] without its query: what logs may show. */
        fun pathOf(url: String): String = url.substringBefore('?').substringAfter("://").let { rest ->
            rest.indexOf('/').let { if (it < 0) "/" else rest.substring(it) }
        }
    }
}
