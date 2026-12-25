package dev.edde746.trackers.simkl

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.DeviceCodeGrant
import dev.edde746.trackers.DevicePoll
import dev.edde746.trackers.SignedInAccount
import dev.edde746.trackers.SimklApiClient
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.TrackerSignIn
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.TokenAnswers
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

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
 * A refusal of Simkl's holds back the requests it covers until its wait is over: the short ones every request of this
 * provider to the API host (sign-in, refresh and revoke included), a spent daily quota or a refused client id only the
 * account's or the registration's own. A held device-code poll answers [DevicePoll.SlowDown] with the wait; a held
 * revoke is skipped. Writes go one at a time, a second apart, since Simkl extends a block on every overage
 * (api.simkl.org/resources/rate-limits). The data host ([publicData]) is a CDN outside those limits.
 *
 * @param clientId the app's Simkl V2 registration (public by design, api.simkl.org/guides/migrating-v1-to-v2).
 * @param legacyClientId the app's V1 registration, for sessions from before AUTH V2; `null` when it has none.
 */
public class SimklProvider internal constructor(
    private val ungated: TrackerHttp,
    private val clientId: String,
    private val legacyClientId: String?,
    private val app: TrackerApp,
    writeSpacing: Duration,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider {
    public constructor(setup: TrackerSetup, clientId: String, legacyClientId: String? = null) : this(
        setup.http(TrackerService.SIMKL),
        clientId,
        legacyClientId,
        setup.app,
        SimklGate.WRITE_SPACING,
        { Clock.System.now().epochSeconds },
    )

    /** Simkl's refusals and write pacing, shared by every account's calls through this provider. */
    private val gate = SimklGate(ungated.timeSource, ungated.clock, ungated.log, clientId, writeSpacing)
    private val http = ungated.gated(gate)

    override val service: TrackerService get() = TrackerService.SIMKL

    override val signIn: TrackerSignIn.DeviceCode = object : TrackerSignIn.DeviceCode {
        /** api.simkl.org/api-reference/oauth2-device, step 1. Simkl's pin page ignores `?user_code=`: no prefill. */
        override suspend fun requestCode(): DeviceCodeGrant {
            val response = http.send(oauth("device", TrackerHttp.AUTH_TIMEOUT, "client_id" to clientId, "scope" to SCOPE))
            return TokenAnswers.deviceCodeGrant(http, response, VERIFICATION_URL, DEFAULT_EXPIRES_IN, prefill = false)
        }

        /**
         * RFC 8628 errors in a 400 body. Simkl records no denial (a declined code stays `authorization_pending` until
         * it expires), and `invalid_client` means the registration isn't a V2 one: polling can't fix that.
         */
        override suspend fun probe(grant: DeviceCodeGrant): DevicePoll {
            val response = try {
                http.send(
                    oauth(
                        "token",
                        TrackerHttp.AUTH_TIMEOUT,
                        "grant_type" to TokenAnswers.DEVICE_CODE_GRANT,
                        "client_id" to clientId,
                        "device_code" to grant.deviceCode,
                    ),
                )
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
            return session.copy(username = account(session)?.username)
        }

        /**
         * `GET /users/settings`: the display name and the account's id (a number or a string); a null or blank one is
         * absent, and an answer naming neither is `null`.
         */
        override suspend fun account(session: TrackerSession): SignedInAccount? {
            val token = session.accessToken
            val request = SimklApi.identified(HttpMethod.Get, clientIdFor(token), app, "/users/settings", timeout = TrackerHttp.AUTH_TIMEOUT)
            return TokenAnswers.lookup(http, { http.send(request, token) }) { settings ->
                val name = settings.obj?.get("user").obj?.get("name").string?.takeIf { it.isNotBlank() }
                val id = (settings.obj?.get("account").obj?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (name == null && id == null) null else SignedInAccount(name, id)
            }
        }
    }

    /** api.simkl.org/api-reference/oauth2-tokens: the refresh token comes back unchanged, its 180 days renewed. */
    override val refresher: TokenRefresher = TokenAnswers.refresher(http, nowEpochSeconds) { refreshToken ->
        oauth("token", TrackerHttp.REFRESH_TIMEOUT, "grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken)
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
            http.send(oauth("revoke", TrackerHttp.REVOKE_TIMEOUT, "client_id" to clientId, "token" to (session.refreshToken ?: session.accessToken)))
        }
    }

    override fun isLegacy(session: TrackerSession): Boolean = !isV2AccessToken(session.accessToken)

    /**
     * A public file of Simkl's data host (`data.simkl.in`, a CDN; `/discover/trending/movies/week_100.json`): asked
     * without a token, and neither held nor paced with the API's requests.
     *
     * @throws TrackerException.Api when it answers other than 2xx or not JSON.
     */
    public suspend fun publicData(path: String): JsonElement =
        ungated.fetch(SimklApi.identified(HttpMethod.Get, clientId, app, path, base = DATA)).json()

    internal fun api(credentials: TrackerCredentials) = SimklApi(http, credentials, gate, ::clientIdFor, app)

    /** The registration [accessToken] belongs to: V2 for a V2 token (or none), the legacy one otherwise. */
    internal fun clientIdFor(accessToken: String?): String =
        if (accessToken == null || isV2AccessToken(accessToken)) clientId else legacyClientId ?: clientId

    private fun oauth(route: String, timeout: Duration, vararg fields: Pair<String, String>) =
        TrackerHttp.Request(HttpMethod.Post, "$API/oauth2/$route", body = ApiBody.form(fields.asList()), timeout = timeout)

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
