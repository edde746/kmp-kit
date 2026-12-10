package dev.edde746.trackers.client

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.Log
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Reading OAuth token answers into [TrackerSession]s. */
internal object TokenAnswers {
    /**
     * The session in an OAuth token answer: `access_token`, `refresh_token`, `expires_in` seconds and, where the
     * service sends it (Trakt), `created_at`. A service whose tokens refresh must send a refresh token and an expiry:
     * without the one the session could never be renewed, without the other it would never be renewed ahead, so the
     * answer fails now rather than at the first expiry. Every refreshing service documents both (Trakt, Simkl,
     * MDBList, MyAnimeList).
     *
     * @param keepRefreshToken the refresh token to keep when the answer repeats none (Simkl's refresh is non-rotating).
     * @throws TrackerException.Auth (permanent) when a required refresh token is missing; (transient) when there is
     *   no access token or no expiry.
     */
    fun session(
        service: TrackerService,
        token: JsonObject,
        nowEpochSeconds: Long,
        refreshable: Boolean,
        keepRefreshToken: String? = null,
        username: String? = null,
    ): TrackerSession {
        val access = token["access_token"].string?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.Auth(service, "token answer without an access token", permanent = false)
        val refresh = token["refresh_token"].string?.takeIf { it.isNotEmpty() } ?: keepRefreshToken
        if (refreshable && refresh == null) throw TrackerException.Auth(service, "missing refresh token", permanent = true)
        val createdAt = token["created_at"].flexibleLong ?: nowEpochSeconds
        val expiresIn = token["expires_in"].flexibleLong
        if (refreshable && expiresIn == null) throw TrackerException.Auth(service, "token answer without an expiry", permanent = false)
        return TrackerSession(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expiresIn?.let { createdAt + it },
            username = username,
            createdAt = createdAt,
        )
    }

    /** [session] for a sign-in: a token answer the session can't be built from fails the sign-in. */
    fun signInSession(service: TrackerService, token: JsonObject, nowEpochSeconds: Long): TrackerSession = try {
        session(service, token, nowEpochSeconds, refreshable = true)
    } catch (e: TrackerException.Auth) {
        throw TrackerException.SignIn(service, e.message.orEmpty())
    }

    /**
     * The RFC 8628 §3.5 poll answer by its `error` code (Simkl, MDBList): success needs a 200 with an access token. A
     * 429 is throttling whatever its body says: [DevicePoll.SlowDown] with its `Retry-After`. An unknown code keeps
     * polling: the poller's deadline still ends the flow, and giving up on it could abandon an approval the user is
     * about to finish.
     */
    fun devicePoll(http: TrackerHttp, response: TrackerHttp.Response, expiredCodes: Set<String> = setOf("expired_token")): DevicePoll {
        if (response.status == 429) return DevicePoll.SlowDown(TrackerHttp.retryAfterSeconds(response.headers)?.seconds)
        val body = response.fields()
        if (response.isSuccess && body["access_token"].string != null) return DevicePoll.Success(body)
        val error = body["error"].string
        return when {
            error == "authorization_pending" -> DevicePoll.Pending
            error == "slow_down" -> DevicePoll.SlowDown()
            error == "access_denied" -> DevicePoll.Denied
            error != null && error in expiredCodes -> DevicePoll.Expired
            else -> {
                http.log.w { "${http.service.id} device poll: unexpected answer (HTTP ${response.status}, error ${errorCode(error)})" }
                DevicePoll.Pending
            }
        }
    }

    /**
     * The RFC 8628 §3.2 device authorization answer (Simkl, MDBList). A missing `verification_uri` falls back to
     * [fallbackUrl]; with [prefill], a missing complete URI carries the code as `?user_code=`, which MDBList's device
     * page fills its form from (Simkl's ignores it, so it gets none).
     *
     * @throws TrackerException.SignIn on a non-200 answer or one without a device or user code.
     */
    fun deviceCodeGrant(
        service: TrackerService,
        response: TrackerHttp.Response,
        fallbackUrl: String,
        defaultExpiry: Long,
        prefill: Boolean,
    ): DeviceCodeGrant {
        if (response.status != 200) throw deviceCodeRefused(service, response.status)
        val body = response.fields()
        val deviceCode = body["device_code"].string ?: throw deviceCodeRefused(service, response.status)
        val userCode = body["user_code"].string ?: throw deviceCodeRefused(service, response.status)
        val verificationUrl = body["verification_uri"].string ?: fallbackUrl
        return DeviceCodeGrant(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUrl = verificationUrl,
            verificationUrlComplete = body["verification_uri_complete"].string
                ?: if (prefill) "${verificationUrl.substringBefore('?')}?user_code=${userCode.encodeURLParameter()}" else null,
            expiresInSeconds = body["expires_in"].flexibleLong ?: defaultExpiry,
            intervalSeconds = body["interval"].flexibleLong ?: DEFAULT_INTERVAL,
        )
    }

    /** A device code request [service] answered [status] to, or answered without a code. */
    fun deviceCodeRefused(service: TrackerService, status: Int): TrackerException.SignIn =
        TrackerException.SignIn(service, "device code request answered HTTP $status")

    /**
     * Looks up something about the account right after sign-in ([read] from the answer of [url]), sent [through] the
     * service's limits. Best effort: any failure (a held request too), or an answer [read] finds nothing in, is `null`
     * and the sign-in goes on.
     */
    suspend fun <T : Any> lookup(
        http: TrackerHttp,
        url: String,
        accessToken: String,
        headers: Map<String, String> = emptyMap(),
        method: HttpMethod = HttpMethod.Get,
        body: TrackerHttp.Body? = null,
        through: suspend (suspend () -> TrackerHttp.Response) -> TrackerHttp.Response = { it() },
        read: (JsonElement) -> T?,
    ): T? = try {
        val response = through { http.send(method, url, headers, body, TrackerHttp.AUTH_TIMEOUT, bearer = accessToken) }
        if (response.isSuccess) read(response.json()) else {
            http.log.d { "${http.service.id}: account lookup answered HTTP ${response.status}" }
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        http.log.d { "${http.service.id}: account lookup failed (${e::class.simpleName})" }
        null
    }

    /** [lookup] of the account's display name; a blank one is none. */
    suspend fun username(
        http: TrackerHttp,
        url: String,
        accessToken: String,
        headers: Map<String, String> = emptyMap(),
        method: HttpMethod = HttpMethod.Get,
        body: TrackerHttp.Body? = null,
        through: suspend (suspend () -> TrackerHttp.Response) -> TrackerHttp.Response = { it() },
        read: (JsonElement) -> String?,
    ): String? = lookup(http, url, accessToken, headers, method, body, through) { read(it)?.takeIf(String::isNotBlank) }

    /** The token endpoint's verdict on a refused refresh: 400/401/403 is a dead grant; anything else may pass. */
    fun refreshFailure(http: TrackerHttp, status: Int): TrackerException.Auth {
        val permanent = status == 400 || status == 401 || status == 403
        http.log.w { "${http.service.id}: token refresh refused (HTTP $status)" + if (permanent) ", signing the account out" else ", will retry later" }
        return TrackerException.Auth(http.service, "refresh failed", status, permanent)
    }

    /** Runs a best-effort revoke: failures are logged, never thrown. */
    suspend fun revokeQuietly(http: TrackerHttp, block: suspend () -> TrackerHttp.Response) {
        try {
            val response = block()
            if (!response.isSuccess) http.log.d { "${http.service.id}: revoke answered HTTP ${response.status}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            http.log.d { "${http.service.id}: revoke failed (${e::class.simpleName}), non-fatal" }
        }
    }

    /** An error code as a log may show it: one of the OAuth codes ([LOGGED_CODES]), or a fixed label for anything else. */
    private fun errorCode(error: String?): String = when (error) {
        null -> "none"
        in LOGGED_CODES -> error
        else -> "unrecognised"
    }

    /** The RFC 6749 §5.2 and RFC 8628 §3.5 error codes: the only server text a log carries. */
    private val LOGGED_CODES = setOf(
        "invalid_request", "invalid_client", "invalid_grant", "unauthorized_client", "unsupported_grant_type", "invalid_scope",
        "authorization_pending", "slow_down", "access_denied", "expired_token",
    )

    /** The RFC 8628 §3.4 `grant_type` of a device access token request. */
    const val DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

    /** RFC 8628 §3.2: the poll interval when the answer names none. */
    private const val DEFAULT_INTERVAL = 5L
}
