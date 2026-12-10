package dev.edde746.trackers.mdblist

import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.ExternalIds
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
import dev.edde746.trackers.client.imdbId
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsProvider
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock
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
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider, TrackerCatalogProvider, TrackerRatingsProvider {
    public constructor(setup: TrackerSetup, clientId: String) :
        this(setup.http(TrackerService.MDBLIST), clientId, { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.MDBLIST

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        /** MDBList's device page fills its form from `?user_code=`. */
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = http.send(
                HttpMethod.Post,
                "$API/oauth/device-authorization/",
                body = TrackerHttp.Body.Form(listOf("client_id" to clientId, "scope" to SCOPE)),
                timeout = TrackerHttp.AUTH_TIMEOUT,
            )
            return TokenAnswers.deviceCodeGrant(service, response, VERIFICATION_URL, DEFAULT_EXPIRES_IN, prefill = true)
        }

        /**
         * The poll state is the body's RFC 8628 `error` (pending and slow-down both arrive as HTTP 400);
         * `device_not_found` is MDBList's own code for a grant that is gone, terminal like an expiry.
         */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                http.send(
                    HttpMethod.Post,
                    "$API/oauth/token/",
                    body = TrackerHttp.Body.Form(
                        listOf("grant_type" to TokenAnswers.DEVICE_CODE_GRANT, "device_code" to grant.deviceCode, "client_id" to clientId),
                    ),
                    timeout = TrackerHttp.AUTH_TIMEOUT,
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
            TokenAnswers.username(http, "$API/user", session.accessToken) { user -> user.obj?.get("username").string }
                ?.let { SignedInAccount(it, id = null) }
    }

    /** A public client: the refresh carries the client id only. */
    override val refresher: TokenRefresher = TokenRefresher { session ->
        val refreshToken = session.refreshToken?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.Auth(service, "missing refresh token", permanent = true)
        val response = http.send(
            HttpMethod.Post,
            "$API/oauth/token/",
            body = TrackerHttp.Body.Form(listOf("grant_type" to "refresh_token", "refresh_token" to refreshToken, "client_id" to clientId)),
            timeout = TrackerHttp.REFRESH_TIMEOUT,
        )
        if (response.status != 200) throw TokenAnswers.refreshFailure(http, response.status)
        TokenAnswers.session(service, response.fields(), nowEpochSeconds(), refreshable = true, username = session.username)
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = MdblistTracker(api(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = MdblistCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = MdblistRatings(api(credentials))

    /** The account's own MDBList requests ([TrackerApiClient]); the token rides the `Authorization` header. */
    public fun client(credentials: TrackerCredentials): TrackerApiClient = AccountApiClient(http, credentials, API)

    // The grant ends with its refresh token: MDBList answers 200 to revoking an access token but goes on accepting it
    // until it expires (seen 2026-10-07), while a revoked refresh token no longer refreshes.
    override suspend fun revoke(session: TrackerSession): Unit = TokenAnswers.revokeQuietly(http) {
        http.send(
            HttpMethod.Post,
            "$API/oauth/revoke_token/",
            body = TrackerHttp.Body.Form(listOf("token" to (session.refreshToken ?: session.accessToken), "client_id" to clientId)),
            timeout = TrackerHttp.REVOKE_TIMEOUT,
        )
    }

    private fun api(credentials: TrackerCredentials) = MdblistApi(http, credentials)

    internal companion object {
        const val API = "https://api.mdblist.com"
        const val VERIFICATION_URL = "https://mdblist.com/oauth/device/"

        /** The only scope MDBList offers: profile, lists, watchlist, ratings and playback state. */
        const val SCOPE = "write"
        private const val DEFAULT_EXPIRES_IN = 1800L
    }
}

/**
 * The account's authenticated MDBList calls. The token rides the `Authorization` header, never the `?apikey=` query
 * form, so credentials never enter a URL. The scrobble endpoints answer 201, the sync endpoints 200.
 */
internal class MdblistApi(private val http: TrackerHttp, private val credentials: TrackerCredentials) {
    init {
        http.requireAccount(credentials)
    }

    val log get() = http.log

    suspend fun get(path: String): TrackerHttp.Response =
        http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Get, MdblistProvider.API + path, accept = { isOk(it) })

    suspend fun post(path: String, body: JsonObject): TrackerHttp.Response =
        http.authorized(credentials, TrackerHttp.Unauthorized.REFRESH, HttpMethod.Post, MdblistProvider.API + path, body = TrackerHttp.Body.Json(body), accept = { isOk(it) })

    private companion object {
        fun isOk(status: Int): Boolean = status == 200 || status == 201 || status == 204
    }
}

/** MDBList's id block for an item: IMDb and TMDB, never TVDB; `null` without either. */
internal fun mdblistIds(external: ExternalIds): JsonObject? = buildJsonObject {
    external.imdbId?.let { put("imdb", it) }
    external.tmdb?.let { put("tmdb", it) }
}.takeIf { it.isNotEmpty() }
