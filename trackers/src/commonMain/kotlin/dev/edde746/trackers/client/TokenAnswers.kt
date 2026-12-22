package dev.edde746.trackers.client

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import io.ktor.http.encodeURLParameter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Reading OAuth token answers into [TrackerSession]s. */
internal object TokenAnswers {
    /**
     * The session in an OAuth token answer: `access_token`, `refresh_token` and `expires_in` seconds, counted from
     * [nowEpochSeconds] on the device's clock, the one the session's expiry is checked against. An answer without a
     * refresh token keeps the one of [previous], the session it refreshes (RFC 6749 §6).
     *
     * @throws TrackerException.Auth (permanent) when there is no refresh token to keep; (transient) when there is no
     *   access token or no expiry, without which the session would never be renewed ahead.
     */
    fun session(service: TrackerService, token: JsonObject, nowEpochSeconds: Long, previous: TrackerSession? = null): TrackerSession {
        val access = token["access_token"].string?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.Auth(service, "token answer without an access token", permanent = false)
        val refresh = token["refresh_token"].string?.takeIf { it.isNotEmpty() } ?: previous?.refreshToken
            ?: throw TrackerException.Auth(service, "missing refresh token", permanent = true)
        val expiresIn = token["expires_in"].flexibleLong
            ?: throw TrackerException.Auth(service, "token answer without an expiry", permanent = false)
        return TrackerSession(access, refresh, nowEpochSeconds + expiresIn, previous?.username, nowEpochSeconds)
    }

    /** [session] for a sign-in: a token answer the session can't be built from fails the sign-in. */
    fun signInSession(service: TrackerService, token: JsonObject, nowEpochSeconds: Long): TrackerSession = try {
        session(service, token, nowEpochSeconds)
    } catch (e: TrackerException.Auth) {
        throw TrackerException.SignIn(service, e.message.orEmpty())
    }

    /** The refresher whose token request for a refresh token is [request]. */
    fun refresher(http: TrackerHttp, nowEpochSeconds: () -> Long, request: (refreshToken: String) -> TrackerHttp.Request): TokenRefresher =
        TokenRefresher { session ->
            val refreshToken = session.refreshToken?.takeIf { it.isNotEmpty() }
                ?: throw TrackerException.Auth(http.service, "missing refresh token", permanent = true)
            val response = http.send(request(refreshToken))
            if (response.status != 200) throw refreshFailure(http, response)
            session(http.service, response.fields(), nowEpochSeconds(), previous = session)
        }

    /**
     * The token endpoint's verdict on a refused refresh: a 400 or 401 means the grant is dead (services name it
     * differently: `invalid_grant`, or `invalid_request` from OAuth servers like MyAnimeList's), unless its error is
     * about the app's registration or request ([CLIENT_ERRORS]). Anything else, a 403 block included, may pass.
     */
    private fun refreshFailure(http: TrackerHttp, response: TrackerHttp.Response): TrackerException.Auth {
        val status = response.status
        val error = response.fields()["error"].string
        val permanent = (status == 400 || status == 401) && error !in CLIENT_ERRORS
        http.log.w {
            "${http.service.id}: token refresh refused (HTTP $status, error ${errorCode(error)})" +
                if (permanent) ", signing the account out" else ", will retry later"
        }
        return TrackerException.Auth(http.service, "refresh failed", status, permanent)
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
     * @throws TrackerException as [deviceCodeRefused] on a non-200 answer or one without a device or user code.
     */
    fun deviceCodeGrant(
        http: TrackerHttp,
        response: TrackerHttp.Response,
        fallbackUrl: String,
        defaultExpiry: Long,
        prefill: Boolean,
    ): DeviceCodeGrant {
        if (response.status != 200) throw deviceCodeRefused(http, response)
        val body = response.fields()
        val deviceCode = body["device_code"].string ?: throw deviceCodeRefused(http, response)
        val userCode = body["user_code"].string ?: throw deviceCodeRefused(http, response)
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

    /** The failure of a device code request answered without a code: a 429 or 5xx may pass, anything else refuses the sign-in. */
    fun deviceCodeRefused(http: TrackerHttp, response: TrackerHttp.Response): TrackerException =
        if (response.status == 429 || response.status >= 500) {
            http.failure(response)
        } else {
            TrackerException.SignIn(http.service, "device code request answered HTTP ${response.status}")
        }

    /**
     * Something about the account, which [read] finds in the answer to [request]. Best effort: any failure, or an
     * answer [read] finds nothing in, is `null`.
     */
    suspend fun <T : Any> lookup(http: TrackerHttp, request: suspend () -> TrackerHttp.Response, read: (JsonElement) -> T?): T? = try {
        val response = request()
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
    suspend fun username(http: TrackerHttp, request: suspend () -> TrackerHttp.Response, read: (JsonElement) -> String?): String? =
        lookup(http, request) { read(it)?.takeIf(String::isNotBlank) }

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

    /** The RFC 6749 §5.2 codes that blame the app's registration or request, not the user's grant. */
    private val CLIENT_ERRORS = setOf("invalid_client", "unauthorized_client", "unsupported_grant_type", "invalid_scope")

    /** The RFC 6749 §5.2 and RFC 8628 §3.5 error codes: the only server text a log carries. */
    private val LOGGED_CODES = CLIENT_ERRORS +
        setOf("invalid_request", "invalid_grant", "authorization_pending", "slow_down", "access_denied", "expired_token")

    /** The RFC 8628 §3.4 `grant_type` of a device access token request. */
    const val DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

    /** RFC 8628 §3.2: the poll interval when the answer names none. */
    private const val DEFAULT_INTERVAL = 5L
}
