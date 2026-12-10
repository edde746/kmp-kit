package dev.edde746.trackers.anilist

import dev.edde746.trackers.ApiFailureCategory
import dev.edde746.trackers.RelayResult
import dev.edde746.trackers.TokenRefresher
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.AnilistApiClient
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
import dev.edde746.trackers.client.arr
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import dev.edde746.trackers.ratings.TrackerRatingsProvider
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.HttpMethod
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * AniList: sign-in through the OAuth relay (AniList's authorization-code grant, exchanged by the relay,
 * which holds the client secret), series progress, ratings, and the planning list and the season's airing anime as
 * catalog rows.
 *
 * AniList's tokens last a year and don't refresh: a 401 ends the session and the user signs in again. AniList has no
 * revocation endpoint.
 */
public class AnilistProvider internal constructor(
    private val http: TrackerHttp,
    private val nowEpochSeconds: () -> Long,
) : TrackerProvider, TrackerCatalogProvider, TrackerRatingsProvider {
    public constructor(setup: TrackerSetup) : this(setup.http(TrackerService.ANILIST), { Clock.System.now().epochSeconds })

    override val service: TrackerService get() = TrackerService.ANILIST

    override val signIn: TrackerSignIn.Relay = object : TrackerSignIn.Relay {
        override suspend fun session(result: RelayResult): TrackerSession {
            val now = nowEpochSeconds()
            val username = TokenAnswers.username(
                http,
                API,
                result.accessToken,
                method = HttpMethod.Post,
                body = TrackerHttp.Body.Json(buildJsonObject { put("query", "query { Viewer { name } }") }),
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

    override fun tracker(credentials: TrackerCredentials): Tracker = AnilistTracker(AnilistApi(http, credentials))

    override fun catalog(credentials: TrackerCredentials): TrackerCatalogSource =
        AnilistCatalog(AnilistApi(http, credentials), nowEpochSeconds)

    override fun ratings(credentials: TrackerCredentials): TrackerRatingsSource = AnilistRatings(AnilistApi(http, credentials))

    /** The account's own GraphQL queries and mutations ([AnilistApiClient]). */
    public fun client(credentials: TrackerCredentials): AnilistApiClient = object : AnilistApiClient {
        private val api = AnilistApi(http, credentials)

        override val service: TrackerService get() = TrackerService.ANILIST

        override suspend fun query(document: String, variables: JsonObject?): JsonObject = api.query(document, variables)
    }

    override suspend fun revoke(session: TrackerSession) {
        http.log.d { "anilist: no revocation endpoint, the token is only forgotten" }
    }

    internal companion object {
        const val API = "https://graphql.anilist.co"

        /** AniList's tokens last a year (the fallback when the relay omits `expiresIn`). */
        private const val DEFAULT_EXPIRES_IN = 365L * 24 * 60 * 60
    }
}

/**
 * The account's GraphQL calls. Only a 200 is success, and even a 200 may carry `errors`
 * (docs.anilist.co/guide/graphql/errors), which fail the call as [ApiFailureCategory.GRAPHQL_ERRORS]. A media AniList
 * doesn't know answers HTTP 404 with a "Not Found." error, and an answer whose error says 404
 * (`{"data":null,"errors":[{"status":404}]}`) fails the same way, as `Api` with status 404, which the callers read as
 * "none". A 401 signs the account out; a 429 is rate limited with `Retry-After` (docs.anilist.co/guide/rate-limiting).
 */
internal class AnilistApi(private val http: TrackerHttp, private val credentials: TrackerCredentials) {
    init {
        http.requireAccount(credentials)
    }

    val log get() = http.log

    /** The `data` object of [query]'s answer; an answer without one is [ApiFailureCategory.UNREADABLE]. */
    suspend fun query(query: String, variables: JsonObject? = null): JsonObject {
        val body = buildJsonObject {
            put("query", query)
            if (variables != null) put("variables", variables)
        }
        val response = http.authorized(
            credentials,
            TrackerHttp.Unauthorized.INVALIDATE,
            HttpMethod.Post,
            AnilistProvider.API,
            body = TrackerHttp.Body.Json(body),
            accept = { it == 200 },
        )
        val answer = response.jsonObject()
        val errors = answer["errors"].arr
        if (!errors.isNullOrEmpty()) {
            val notFound = errors.objects.any { it["status"].flexibleInt == 404 }
            throw TrackerException.Api(TrackerService.ANILIST, if (notFound) 404 else response.status, ApiFailureCategory.GRAPHQL_ERRORS)
        }
        return answer["data"].obj ?: throw response.unreadable("an object with data")
    }
}
