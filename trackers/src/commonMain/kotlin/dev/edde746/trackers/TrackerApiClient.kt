package dev.edde746.trackers

import dev.edde746.trackers.anilist.AnilistProvider
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.client.arr
import dev.edde746.trackers.client.flexibleInt
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.orNullIfUnknown
import dev.edde746.trackers.client.string
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.content.TextContent
import io.ktor.http.formUrlEncode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An account's own requests to its service's API, for what the library's trackers, catalogs and ratings don't cover
 * (search, people, detail records). They go out as the library's own do: with the account's token (a 401 refreshes it
 * once, or signs the account out where tokens don't refresh), the app's registration and user agent, the body cap, the
 * same log redaction (method, path and status only), and through the service's limits: Simkl's hold and write pacing
 * are the provider's, shared with its other calls.
 *
 * A `path` is relative to the service's API base (`/search/movie,show`); a `query` is an encoded query string without
 * its `?` (`query=dune&limit=10`). A path that isn't relative to the base, or that carries a query, a fragment or a `.`
 * or `..` segment, is refused with [IllegalArgumentException] before any request, as is a query with a fragment.
 *
 * A provider's `client(credentials)` refuses another service's account with [IllegalArgumentException], before any
 * request: its token would go to the wrong service.
 *
 * Any 2xx answers. Anything else throws as the library's own requests do: [TrackerException.RateLimited] for a 429
 * (and for Simkl's refusals, MyAnimeList's 403 and AniList's while its API is suspended), [TrackerException.Api] with
 * the status otherwise, [TrackerException.Auth] when the session is dead, [TrackerException.Network] on a timeout or
 * transport failure.
 */
public interface TrackerApiClient {
    public val service: TrackerService

    public suspend fun get(path: String, query: String = ""): ApiResponse

    public suspend fun post(path: String, body: ApiBody? = null, query: String = ""): ApiResponse

    public suspend fun put(path: String, body: ApiBody? = null, query: String = ""): ApiResponse

    public suspend fun delete(path: String, query: String = ""): ApiResponse
}

/**
 * Simkl's requests besides the account's API calls. Neither counts against the user's daily quota at Simkl, so a spent
 * one doesn't hold them; its short holds do.
 */
public interface SimklApiClient : TrackerApiClient {
    /**
     * A catalog record (`/movies/{id}`, `/tv/{id}`, `/anime/{id}`) asked without the account's token, so Simkl's edge
     * cache serves it (api.simkl.org/conventions/headers).
     */
    public suspend fun record(path: String): ApiResponse

    /**
     * `GET /redirect` for [query] (api.simkl.org/api-reference/simkl/redirect), not followed: the `Location` it
     * answers, `null` when it answered without one.
     */
    public suspend fun redirect(query: String): String?
}

/**
 * AniList's GraphQL endpoint as the account. A token AniList refuses (HTTP 401, or a 400 whose error is `Invalid
 * token`) signs the account out: its tokens don't refresh.
 */
public class AnilistApiClient internal constructor(private val http: TrackerHttp, private val credentials: TrackerCredentials) {
    init {
        http.requireAccount(credentials)
    }

    public val service: TrackerService get() = http.service

    internal val log: Log get() = http.log

    /**
     * The `data` object of [document]'s answer with [variables]. An answer with `errors`
     * (docs.anilist.co/guide/graphql/errors) fails as [TrackerException.Api] with
     * [ApiFailureCategory.GRAPHQL_ERRORS] (status 404 when an error says 404, as for a media AniList doesn't know);
     * one without a `data` object as [ApiFailureCategory.UNREADABLE].
     */
    public suspend fun query(document: String, variables: JsonObject? = null): JsonObject {
        val body = ApiBody.json(
            buildJsonObject {
                put("query", document)
                if (variables != null) put("variables", variables)
            },
        )
        val response = http.authorized(credentials, TOKENS, accept = { it == 200 }) { TrackerHttp.Request(HttpMethod.Post, AnilistProvider.API, body = body) }
        val answer = response.jsonObject()
        val errors = answer["errors"].arr
        if (!errors.isNullOrEmpty()) {
            val notFound = errors.objects.any { it["status"].flexibleInt == 404 }
            throw TrackerException.Api(service, if (notFound) 404 else response.status, ApiFailureCategory.GRAPHQL_ERRORS)
        }
        return answer["data"].obj ?: throw response.unreadable("an object with data")
    }

    /** [query], `null` for a media AniList doesn't know. */
    internal suspend fun queryOrNull(document: String, variables: JsonObject): JsonObject? = orNullIfUnknown { query(document, variables) }

    private companion object {
        val TOKENS = TrackerHttp.TokenRule(
            refused = { answer ->
                answer.status == 401 ||
                    answer.status == 400 && answer.fields()["errors"].objects.any { it["message"].string == "Invalid token" }
            },
            refreshes = { false },
        )
    }
}

/** One answer of a [TrackerApiClient] request: its status, headers, and its body as JSON (`null` when empty or not JSON). */
public class ApiResponse(public val status: Int, public val headers: Headers, public val json: JsonElement?) {
    override fun toString(): String = "ApiResponse(status=$status)"
}

/** A request body: JSON, or a form (MyAnimeList's list status). */
public class ApiBody private constructor(internal val content: TextContent) {
    override fun toString(): String = "ApiBody"

    public companion object {
        public fun json(element: JsonElement): ApiBody = ApiBody(TextContent(element.toString(), ContentType.Application.Json))

        // A bare `application/x-www-form-urlencoded`: MDBList's OAuth endpoints answer 400 to Ktor's form content type,
        // which adds `; charset=UTF-8`.
        public fun form(fields: List<Pair<String, String>>): ApiBody = ApiBody(
            TextContent(Parameters.build { fields.forEach { (name, value) -> append(name, value) } }.formUrlEncode(), ContentType.Application.FormUrlEncoded),
        )
    }
}
