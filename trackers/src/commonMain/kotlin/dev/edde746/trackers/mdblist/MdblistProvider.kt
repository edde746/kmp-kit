package dev.edde746.trackers.mdblist

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.SignedInAccount
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerApiClient
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.TrackerSignIn
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.TokenAnswers
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.AccountApi
import dev.edde746.trackers.client.AccountApiClient
import dev.edde746.trackers.client.imdbId
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * MDBList: device-code sign-in as a public client (no secret, no redirect), live scrobble, watched
 * history, ratings, and the watchlist and the user's lists as catalog rows.
 *
 * Access tokens last 30 days and renew through the refresh grant (api.mdblist.com/docs/authentication/). The OAuth
 * routes need their trailing slash. MDBList asks apps to name themselves in their `User-Agent`
 * ([TrackerSetup.userAgent]).
 *
 * @param clientId the app's MDBList "Device Code" registration.
 */
public class MdblistProvider internal constructor(
    private val http: TrackerHttp,
    private val clientId: String,
    private val app: TrackerApp,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider {
    public constructor(setup: TrackerSetup, clientId: String) :
        this(setup.http(TrackerService.MDBLIST), clientId, setup.app, { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.MDBLIST

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        /** MDBList's device page fills its form from `?user_code=`. */
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = http.send(oauth("device-authorization", TrackerHttp.AUTH_TIMEOUT, "client_id" to clientId, "scope" to SCOPE))
            return TokenAnswers.deviceCodeGrant(http, response, VERIFICATION_URL, DEFAULT_EXPIRES_IN, prefill = true)
        }

        /**
         * The poll state is the body's RFC 8628 `error` (pending and slow-down both arrive as HTTP 400);
         * `device_not_found` is MDBList's own code for a grant that is gone, terminal like an expiry.
         */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                http.send(
                    oauth(
                        "token",
                        TrackerHttp.AUTH_TIMEOUT,
                        "grant_type" to TokenAnswers.DEVICE_CODE_GRANT,
                        "device_code" to grant.deviceCode,
                        "client_id" to clientId,
                    ),
                )
            } catch (e: TrackerException.Network) {
                return DevicePoll.SlowDown()
            }
            return TokenAnswers.devicePoll(http, response, expiredCodes = setOf("expired_token", "device_not_found"))
        }

        override suspend fun session(token: JsonObject): TrackerSession {
            val session = TokenAnswers.signInSession(service, token, nowEpochSeconds())
            return session.copy(username = account(session)?.username)
        }

        /** `GET /user`: the username; no account id. */
        override suspend fun account(session: TrackerSession): SignedInAccount? =
            TokenAnswers.username(
                http,
                { http.send(TrackerHttp.Request(HttpMethod.Get, "$API/user", timeout = TrackerHttp.AUTH_TIMEOUT), session.accessToken) },
            ) { user -> user.obj?.get("username").string }?.let { SignedInAccount(it, id = null) }
    }

    /** A public client: the refresh carries the client id only. */
    override val refresher: TokenRefresher = TokenAnswers.refresher(http, nowEpochSeconds) { refreshToken ->
        oauth("token", TrackerHttp.REFRESH_TIMEOUT, "grant_type" to "refresh_token", "refresh_token" to refreshToken, "client_id" to clientId)
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = MdblistTracker(api(credentials), app, nowEpochSeconds)

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = MdblistCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = MdblistRatings(api(credentials))

    /** The account's own MDBList requests ([TrackerApiClient]). */
    public fun client(credentials: TrackerCredentials): TrackerApiClient = AccountApiClient(api(credentials))

    // The grant ends with its refresh token: MDBList answers 200 to revoking an access token but goes on accepting it
    // until it expires (seen 2026-10-07), while a revoked refresh token no longer refreshes.
    override suspend fun revoke(session: TrackerSession): Unit = TokenAnswers.revokeQuietly(http) {
        http.send(oauth("revoke_token", TrackerHttp.REVOKE_TIMEOUT, "token" to (session.refreshToken ?: session.accessToken), "client_id" to clientId))
    }

    private fun api(credentials: TrackerCredentials) = AccountApi(http, credentials, API)

    private fun oauth(route: String, timeout: Duration, vararg fields: Pair<String, String>) =
        TrackerHttp.Request(HttpMethod.Post, "$API/oauth/$route/", body = ApiBody.form(fields.asList()), timeout = timeout)

    internal companion object {
        const val API = "https://api.mdblist.com"
        const val VERIFICATION_URL = "https://mdblist.com/oauth/device/"

        /** The only scope MDBList offers: profile, lists, watchlist, ratings and playback state. */
        const val SCOPE = "write"
        private const val DEFAULT_EXPIRES_IN = 1800L
    }
}

/**
 * MDBList's id block for an item: IMDb and TMDB, `null` without either. Its schema takes a `tvdb` in some writes but not
 * in the watched removal, a show's rating or the watchlist, and numbers episodes as TMDB does.
 */
internal fun mdblistIds(external: ExternalIds): JsonObject? = buildJsonObject {
    external.imdbId?.let { put("imdb", it) }
    external.tmdb?.let { put("tmdb", it) }
}.takeIf { it.isNotEmpty() }
