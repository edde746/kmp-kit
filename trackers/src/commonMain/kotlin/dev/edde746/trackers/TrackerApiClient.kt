package dev.edde746.trackers

import dev.edde746.trackers.client.TrackerHttp
import io.ktor.http.Headers
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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
 * (and Simkl's refusals), [TrackerException.Api] with the status otherwise, [TrackerException.Auth] when the session is
 * dead, [TrackerException.Network] on a timeout or transport failure.
 */
public interface TrackerApiClient {
    public val service: TrackerService

    public suspend fun get(path: String, query: String = ""): ApiResponse

    public suspend fun post(path: String, body: ApiBody? = null, query: String = ""): ApiResponse

    public suspend fun put(path: String, body: ApiBody? = null, query: String = ""): ApiResponse

    public suspend fun delete(path: String, query: String = ""): ApiResponse
}

/** Simkl's requests besides the account's API calls; all of them are held while Simkl refuses. */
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

/** AniList's GraphQL endpoint as the account. */
public interface AnilistApiClient {
    public val service: TrackerService

    /**
     * The `data` object of [document]'s answer with [variables]. An answer with `errors` fails as
     * [TrackerException.Api] with [ApiFailureCategory.GRAPHQL_ERRORS] (status 404 when an error says 404, as for a
     * media AniList doesn't know); one without a `data` object as [ApiFailureCategory.UNREADABLE].
     */
    public suspend fun query(document: String, variables: JsonObject? = null): JsonObject
}

/** One answer of a [TrackerApiClient] request: its status, headers, and its body as JSON (`null` when empty or not JSON). */
public class ApiResponse(public val status: Int, public val headers: Headers, public val json: JsonElement?) {
    override fun toString(): String = "ApiResponse(status=$status)"
}

/** A request body: JSON, or a form (MyAnimeList's list status). */
public class ApiBody private constructor(internal val body: TrackerHttp.Body) {
    override fun toString(): String = "ApiBody"

    public companion object {
        public fun json(element: JsonElement): ApiBody = ApiBody(TrackerHttp.Body.Json(element))

        public fun form(fields: List<Pair<String, String>>): ApiBody = ApiBody(TrackerHttp.Body.Form(fields))
    }
}
