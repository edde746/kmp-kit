package dev.edde746.trackers.trakt

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.Log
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
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.AccountApiClient
import dev.edde746.trackers.client.Holds
import dev.edde746.trackers.client.TokenAnswers
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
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
 * (developer.trakt.tv/docs/authentication-oauth), so one holder of the session should refresh it ([refresher]) for
 * every device of the account.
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
) : TrackerProvider {
    public constructor(setup: TrackerSetup, clientId: String, clientSecret: String? = null) :
        this(setup.http(TrackerService.TRAKT), clientId, clientSecret?.takeIf { it.isNotBlank() }, { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.TRAKT

    /** [related] and [lists] share it, as they do Trakt's unauthenticated quota. */
    private val publicApi = TraktPublicApi(http, headers())

    /** Trakt's related titles: public, asked with the app's client id alone, without an account. */
    public val related: TraktRelated = TraktRelated(publicApi, http.timeSource)

    /** Trakt's public lists: asked with the app's client id alone, without an account. */
    public val lists: TraktLists = TraktLists(publicApi)

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = http.send(oauth("device/code", TrackerHttp.AUTH_TIMEOUT))
            if (response.status != 200) throw TokenAnswers.deviceCodeRefused(http, response)
            val body = response.fields()
            val deviceCode = body["device_code"].string
            val userCode = body["user_code"].string
            val verificationUrl = body["verification_url"].string
            if (deviceCode == null || userCode == null || verificationUrl == null) throw TokenAnswers.deviceCodeRefused(http, response)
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

        /** The poll state is the HTTP status. */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                http.send(oauth("device/token", TrackerHttp.AUTH_TIMEOUT) { put("code", grant.deviceCode) })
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
            TokenAnswers.username(
                http,
                {
                    val request = TrackerHttp.Request(HttpMethod.Get, "$API/users/settings", headers(), timeout = TrackerHttp.AUTH_TIMEOUT)
                    http.send(request, session.accessToken)
                },
            ) { settings -> settings.obj?.get("user").obj?.get("username").string }?.let { SignedInAccount(it, id = null) }
    }

    override val refresher: TokenRefresher = TokenAnswers.refresher(http, nowEpochSeconds) { refreshToken ->
        oauth("token", TrackerHttp.REFRESH_TIMEOUT) {
            put("refresh_token", refreshToken)
            put("grant_type", "refresh_token")
        }
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = TraktTracker(api(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = TraktCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = TraktRatings(api(credentials))

    /** The account's own Trakt requests ([TrackerApiClient]), sent with Trakt's API version and the app's client id. */
    public fun client(credentials: TrackerCredentials): TrackerApiClient = AccountApiClient(api(credentials))

    override suspend fun revoke(session: TrackerSession): Unit = TokenAnswers.revokeQuietly(http) {
        http.send(oauth("revoke", TrackerHttp.REVOKE_TIMEOUT) { put("token", session.accessToken) })
    }

    private fun api(credentials: TrackerCredentials) = AccountApi(http, credentials, API, headers())

    /** The headers every Trakt call needs. */
    private fun headers(): Map<String, String> = mapOf("trakt-api-version" to "2", "trakt-api-key" to clientId)

    /** An `/oauth` request with [fields] and the app's registration (`client_id`, and `client_secret` where it has one). */
    private fun oauth(route: String, timeout: Duration, fields: JsonObjectBuilder.() -> Unit = {}): TrackerHttp.Request {
        val body = buildJsonObject {
            fields()
            put("client_id", clientId)
            if (clientSecret != null) put("client_secret", clientSecret)
        }
        return TrackerHttp.Request(HttpMethod.Post, "$AUTH/oauth/$route", headers(), ApiBody.json(body), timeout)
    }

    internal companion object {
        const val API = "https://api.trakt.tv"

        /** The host of the `/oauth` routes (developer.trakt.tv/docs/authentication-oauth). */
        const val AUTH = "https://auth.trakt.tv"
        private const val DEFAULT_EXPIRES_IN = 600L
        private const val DEFAULT_INTERVAL = 5L
    }
}

/**
 * Trakt's unauthenticated calls, asked with the app's client id alone: they share 500 a client id and public address
 * every 5 minutes (developer.trakt.tv/docs/rate-limiting), so a 429 to any of them holds all of them for its
 * `Retry-After` (else [HOLD]), failing as [TrackerException.RateLimited] meanwhile. Safe from any thread.
 */
internal class TraktPublicApi(http: TrackerHttp, private val headers: Map<String, String>) {
    private val holds = Holds(TrackerService.TRAKT, http.timeSource)

    private val http = http.gated(object : TrackerHttp.Gate {
        override fun before(request: TrackerHttp.Request, bearer: String?) = holds.check(listOf(EVERY_CALL))

        override fun after(request: TrackerHttp.Request, bearer: String?, response: TrackerHttp.Response) {
            if (response.status != 429) return
            holds.extend(EVERY_CALL, TrackerHttp.retryAfterSeconds(response.headers)?.seconds ?: HOLD)
            log.w { "trakt: public calls rate limited, holding them" }
        }
    })

    val log: Log get() = http.log

    /** A public `GET` of [path]. @throws TrackerException any failure, [TrackerException.RateLimited] while held. */
    suspend fun get(path: String, query: String = ""): TrackerHttp.Response =
        http.fetch(TrackerHttp.Request(HttpMethod.Get, TraktProvider.API + path + if (query.isEmpty()) "" else "?$query", headers))

    companion object {
        val HOLD: Duration = 60.seconds
        private const val EVERY_CALL = "every"
    }
}
