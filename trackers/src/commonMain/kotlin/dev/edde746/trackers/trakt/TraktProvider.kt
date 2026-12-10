package dev.edde746.trackers.trakt

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.SignedInAccount
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerApiClient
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
import dev.edde746.trackers.client.AccountApiClient
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsProvider
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Trakt: device-code sign-in direct with Trakt, live scrobble, watched history, ratings, and the
 * watchlist, recommendations and trending as catalog rows; without an account, related titles ([related]) and public
 * lists ([lists]).
 *
 * Trakt's access tokens last 7 days and its refresh tokens are single-use: every refresh returns a new pair
 * (docs.trakt.tv/docs/authentication-oauth), so one holder of the session should refresh it ([refresher]) for every
 * device of the account.
 *
 * @param clientId the app's Trakt registration. Trakt signs users in with the client ID alone: since 2026-10-01 its
 *   apps get no client secret (developer.trakt.tv/docs/authentication-oauth).
 * @param clientSecret the secret of a registration issued with one, sent on every `/oauth` request; `null` for a
 *   registration without. Optional and deprecated at Trakt, but a registration that has one may still require it.
 */
public class TraktProvider internal constructor(
    private val http: TrackerHttp,
    private val clientId: String,
    private val clientSecret: String?,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider, TrackerCatalogProvider, TrackerRatingsProvider {
    public constructor(setup: TrackerSetup, clientId: String, clientSecret: String? = null) :
        this(setup.http(TrackerService.TRAKT), clientId, clientSecret?.takeIf { it.isNotBlank() }, { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.TRAKT

    /** Trakt's unauthenticated quota, which [related] and [lists] share. */
    private val publicGate = TraktPublicGate(http, headers())

    /** Trakt's related titles: public, asked with the app's client id alone, without an account. */
    public val related: TraktRelated = TraktRelated(publicGate, http.timeSource)

    /** Trakt's public lists: asked with the app's client id alone, without an account. */
    public val lists: TraktLists = TraktLists(publicGate)

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = http.send(
                HttpMethod.Post,
                "$API/oauth/device/code",
                headers(),
                TrackerHttp.Body.Json(withClient {}),
                TrackerHttp.AUTH_TIMEOUT,
            )
            if (response.status != 200) throw TokenAnswers.deviceCodeRefused(service, response.status)
            val body = response.fields()
            val deviceCode = body["device_code"].string
            val userCode = body["user_code"].string
            val verificationUrl = body["verification_url"].string
            if (deviceCode == null || userCode == null || verificationUrl == null) throw TokenAnswers.deviceCodeRefused(service, response.status)
            return DeviceCodeGrant(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUrl = verificationUrl,
                // Trakt's activation page takes the code as a path segment (`auth.trakt.tv/activate/ABCD1234` carries
                // it through sign-in as `user_code`).
                verificationUrlComplete = "${verificationUrl.trimEnd('/')}/${userCode.encodeURLPathPart()}",
                expiresInSeconds = body["expires_in"].flexibleLong ?: DEFAULT_EXPIRES_IN,
                intervalSeconds = body["interval"].flexibleLong ?: DEFAULT_INTERVAL,
            )
        }

        /** docs.trakt.tv/reference/postoauthdevicetoken: the poll state is the HTTP status. */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                http.send(
                    HttpMethod.Post,
                    "$API/oauth/device/token",
                    headers(),
                    TrackerHttp.Body.Json(withClient { put("code", grant.deviceCode) }),
                    TrackerHttp.AUTH_TIMEOUT,
                )
            } catch (e: TrackerException.Network) {
                // Unreachable for a moment: poll less often until the code expires (RFC 8628 §3.5).
                return DevicePoll.SlowDown()
            }
            return when (response.status) {
                200 -> DevicePoll.Success(response.fields())
                400 -> DevicePoll.Pending
                404, 410 -> DevicePoll.Expired
                409, 418 -> DevicePoll.Denied
                429 -> DevicePoll.SlowDown(TrackerHttp.retryAfterSeconds(response.headers)?.seconds)
                else -> {
                    http.log.w { "trakt device poll: unexpected HTTP ${response.status}" }
                    DevicePoll.Pending
                }
            }
        }

        override suspend fun session(token: JsonObject): TrackerSession {
            val session = TokenAnswers.signInSession(service, token, nowEpochSeconds())
            return session.copy(username = account(session)?.username)
        }

        /** `GET /users/settings`: the username; Trakt gives apps no stable account id there. */
        override suspend fun account(session: TrackerSession): SignedInAccount? =
            TokenAnswers.username(http, "$API/users/settings", session.accessToken, headers()) { settings ->
                settings.obj?.get("user").obj?.get("username").string
            }?.let { SignedInAccount(it, id = null) }
    }

    override val refresher: TokenRefresher = TokenRefresher { session ->
        val refreshToken = session.refreshToken?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.Auth(service, "missing refresh token", permanent = true)
        val response = http.send(
            HttpMethod.Post,
            "$API/oauth/token",
            headers(),
            TrackerHttp.Body.Json(
                withClient {
                    put("refresh_token", refreshToken)
                    put("grant_type", "refresh_token")
                },
            ),
            TrackerHttp.REFRESH_TIMEOUT,
        )
        if (response.status != 200) throw TokenAnswers.refreshFailure(http, response.status)
        TokenAnswers.session(service, response.fields(), nowEpochSeconds(), refreshable = true, username = session.username)
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = TraktTracker(api(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = TraktCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = TraktRatings(api(credentials))

    /** The account's own Trakt requests ([TrackerApiClient]), sent with Trakt's API version and the app's client id. */
    public fun client(credentials: TrackerCredentials): TrackerApiClient = AccountApiClient(http, credentials, API, headers())

    /** docs.trakt.tv/reference/postoauthrevoke. */
    override suspend fun revoke(session: TrackerSession): Unit = TokenAnswers.revokeQuietly(http) {
        http.send(
            HttpMethod.Post,
            "$API/oauth/revoke",
            headers(),
            TrackerHttp.Body.Json(withClient { put("token", session.accessToken) }),
            TrackerHttp.REVOKE_TIMEOUT,
        )
    }

    private fun api(credentials: TrackerCredentials) = TraktApi(http, credentials, headers())

    /** The headers every Trakt call needs (docs.trakt.tv/docs/getting-started). */
    private fun headers(): Map<String, String> = mapOf("trakt-api-version" to "2", "trakt-api-key" to clientId)

    /** An `/oauth` body with [fields] and the app's registration (`client_id`, and `client_secret` where it has one). */
    private fun withClient(fields: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        fields()
        put("client_id", clientId)
        if (clientSecret != null) put("client_secret", clientSecret)
    }

    internal companion object {
        const val API = "https://api.trakt.tv"
        private const val DEFAULT_EXPIRES_IN = 600L
        private const val DEFAULT_INTERVAL = 5L
    }
}

/** The account's authenticated Trakt calls: a 401 refreshes once, a 429 is rate limited. */
internal class TraktApi(
    private val http: TrackerHttp,
    private val credentials: TrackerCredentials,
    private val headers: Map<String, String>,
) {
    init {
        http.requireAccount(credentials)
    }

    val log get() = http.log

    suspend fun get(path: String): TrackerHttp.Response =
        http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Get, TraktProvider.API + path, headers)

    suspend fun post(path: String, body: JsonObject, accept: (Int) -> Boolean = { isWriteOk(it) }): TrackerHttp.Response =
        http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Post, TraktProvider.API + path, headers, TrackerHttp.Body.Json(body), accept)

    companion object {
        /** What a write accepts by default. */
        fun isWriteOk(status: Int): Boolean = status == 200 || status == 201 || status == 204

        /**
         * A scrobble also accepts 409: Trakt takes one scrobble per item within its window and answers the rest with
         * a conflict carrying the earlier `watched_at` (docs.trakt.tv/reference/postscrobblestop).
         */
        fun isScrobbleOk(status: Int): Boolean = status == 200 || status == 201 || status == 409
    }
}

/**
 * Trakt's unauthenticated calls, asked with the app's client id alone: they share 500 a client id and public address
 * every 5 minutes (developer.trakt.tv/docs/rate-limiting), so a 429 to any of them holds all of them for its
 * `Retry-After` (else [HOLD]), failing as [TrackerException.RateLimited] meanwhile; holds only extend. Safe from any
 * thread.
 */
internal class TraktPublicGate(private val http: TrackerHttp, private val headers: Map<String, String>) {
    private val heldUntil = MutableStateFlow<ComparableTimeMark?>(null)

    val log get() = http.log

    /** A public `GET` of [path]. @throws TrackerException any failure, [TrackerException.RateLimited] while held. */
    suspend fun get(path: String): TrackerHttp.Response {
        heldUntil.value?.let { until ->
            val remaining = -until.elapsedNow()
            if (remaining.isPositive()) throw TrackerException.RateLimited(TrackerService.TRAKT, (remaining + 999.milliseconds).inWholeSeconds)
        }
        val response = http.send(HttpMethod.Get, TraktProvider.API + path, headers)
        if (response.isSuccess) return response
        val failure = http.failure(response)
        if (failure is TrackerException.RateLimited) {
            val until = http.timeSource.markNow() + (failure.retryAfterSeconds?.seconds ?: HOLD)
            heldUntil.update { current -> if (current == null || until > current) until else current }
            log.w { "trakt: public calls rate limited, holding them" }
        }
        throw failure
    }

    companion object {
        val HOLD: Duration = 60.seconds
    }
}
