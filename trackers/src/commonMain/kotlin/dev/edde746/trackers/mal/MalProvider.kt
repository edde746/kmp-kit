package dev.edde746.trackers.mal

import dev.edde746.trackers.RelayResult
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.TrackerApiClient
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
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock

/**
 * MyAnimeList: sign-in through the OAuth relay (MyAnimeList's authorization-code flow with PKCE,
 * run by the relay, which holds the client secret), series progress, ratings, and the plan-to-watch list and the
 * airing ranking as catalog rows.
 *
 * Refreshes go straight to MyAnimeList as a public client (no redirect is involved), which is why the client id ships
 * in the app. MyAnimeList documents no token revocation, so a sign-out only forgets the tokens.
 *
 * @param clientId the app's MyAnimeList registration, the same one its OAuth relay uses.
 */
public class MalProvider internal constructor(
    private val http: TrackerHttp,
    private val clientId: String,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider {
    public constructor(setup: TrackerSetup, clientId: String) :
        this(setup.http(TrackerService.MYANIMELIST), clientId, { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.MYANIMELIST

    override val signIn: TrackerSignIn.Relay = object : TrackerSignIn.Relay {
        override suspend fun session(result: RelayResult): TrackerSession {
            val refreshToken = result.refreshToken?.takeIf { it.isNotEmpty() }
                ?: throw TrackerException.SignIn(service, "missing refresh token")
            val now = nowEpochSeconds()
            val username = TokenAnswers.username(
                http,
                { http.send(TrackerHttp.Request(HttpMethod.Get, "$API/users/@me", timeout = TrackerHttp.AUTH_TIMEOUT), result.accessToken) },
            ) { user -> user.obj?.get("name").string }
            return TrackerSession(
                accessToken = result.accessToken,
                refreshToken = refreshToken,
                expiresAt = now + (result.expiresInSeconds ?: DEFAULT_EXPIRES_IN),
                username = username,
                createdAt = now,
            )
        }
    }

    /** myanimelist.net/apiconfig/references/authorization, "Refresh an access token". */
    override val refresher: TokenRefresher = TokenAnswers.refresher(http, nowEpochSeconds) { refreshToken ->
        TrackerHttp.Request(
            HttpMethod.Post,
            TOKEN_URL,
            body = ApiBody.form(listOf("client_id" to clientId, "grant_type" to "refresh_token", "refresh_token" to refreshToken)),
            timeout = TrackerHttp.REFRESH_TIMEOUT,
        )
    }

    override fun tracker(credentials: TrackerCredentials): Tracker = MalTracker(api(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = MalCatalog(api(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = MalRatings(api(credentials))

    /** The account's own MyAnimeList requests ([TrackerApiClient]), below `/v2`; the list status takes [ApiBody.form]. */
    public fun client(credentials: TrackerCredentials): TrackerApiClient = AccountApiClient(api(credentials))

    override suspend fun revoke(session: TrackerSession) {
        http.log.d { "mal: no revocation endpoint, the tokens are only forgotten" }
    }

    private fun api(credentials: TrackerCredentials) = AccountApi(http.gated(ForbiddenIsBlocked), credentials, API)

    /**
     * The API's 403 is a block of the caller ("DoS detected etc.", myanimelist.net/apiconfig/references/api/v2), not an
     * answer about the request.
     */
    private object ForbiddenIsBlocked : TrackerHttp.Gate {
        override fun after(request: TrackerHttp.Request, bearer: String?, response: TrackerHttp.Response) {
            if (response.status == 403) {
                throw TrackerException.RateLimited(TrackerService.MYANIMELIST, TrackerHttp.retryAfterSeconds(response.headers))
            }
        }
    }

    internal companion object {
        const val API = "https://api.myanimelist.net/v2"
        const val TOKEN_URL = "https://myanimelist.net/v1/oauth2/token"

        /** MyAnimeList's access tokens last 31 days (the fallback when the relay omits `expiresIn`). */
        private const val DEFAULT_EXPIRES_IN = 31L * 24 * 60 * 60
    }
}
