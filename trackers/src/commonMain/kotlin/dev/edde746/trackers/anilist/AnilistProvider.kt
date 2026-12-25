package dev.edde746.trackers.anilist

import dev.edde746.trackers.AnilistApiClient
import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.RelayResult
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSession
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.TrackerSignIn
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.BlockedByForbidden
import dev.edde746.trackers.client.TokenAnswers
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * AniList: sign-in through the OAuth relay (AniList's authorization-code grant, exchanged by the relay,
 * which holds the client secret), series progress, ratings, and the planning list and the airing anime as catalog
 * rows.
 *
 * AniList's tokens last a year and don't refresh: a refused one ends the session and the user signs in again. AniList
 * has no revocation endpoint.
 */
public class AnilistProvider internal constructor(
    private val http: TrackerHttp,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider {
    public constructor(setup: TrackerSetup) : this(setup.http(TrackerService.ANILIST), { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.ANILIST

    /**
     * While AniList's API is suspended every request gets a 403 with a GraphQL error that says so
     * (docs.anilist.co/guide/considerations); one without an error of AniList's own comes from the edge before it.
     */
    private val apiHttp = http.gated(
        BlockedByForbidden { answer ->
            val errors = answer.jsonOrNull().obj?.get("errors").objects
            errors.isEmpty() || errors.any { "temporarily disabled" in it["message"].string.orEmpty() }
        },
    )

    override val signIn: TrackerSignIn.Relay = object : TrackerSignIn.Relay {
        override suspend fun session(result: RelayResult): TrackerSession {
            val now = nowEpochSeconds()
            val viewer = ApiBody.json(buildJsonObject { put("query", "query { Viewer { name } }") })
            val username = TokenAnswers.username(
                http,
                { http.send(TrackerHttp.Request(HttpMethod.Post, API, body = viewer, timeout = TrackerHttp.AUTH_TIMEOUT), result.accessToken) },
            ) { answer -> answer.obj?.get("data").obj?.get("Viewer").obj?.get("name").string }
            return TrackerSession(
                accessToken = result.accessToken,
                expiresAt = now + (result.expiresInSeconds ?: DEFAULT_EXPIRES_IN),
                username = username,
                createdAt = now,
            )
        }
    }

    override val refresher: TokenRefresher? get() = null

    override fun tracker(credentials: TrackerCredentials): Tracker = AnilistTracker(client(credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource = AnilistCatalog(client(credentials))

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = AnilistRatings(client(credentials))

    /** The account's own GraphQL queries and mutations. */
    public fun client(credentials: TrackerCredentials): AnilistApiClient = AnilistApiClient(apiHttp, credentials)

    override suspend fun revoke(session: TrackerSession) {
        http.log.d { "anilist: no revocation endpoint, the token is only forgotten" }
    }

    internal companion object {
        const val API = "https://graphql.anilist.co"

        /** AniList's tokens last a year (the fallback when the relay omits `expiresIn`). */
        private const val DEFAULT_EXPIRES_IN = 365L * 24 * 60 * 60
    }
}
