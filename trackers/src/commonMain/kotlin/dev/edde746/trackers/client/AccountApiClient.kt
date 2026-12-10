package dev.edde746.trackers.client

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.ApiResponse
import dev.edde746.trackers.TrackerApiClient
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerService
import io.ktor.http.HttpMethod

/**
 * [TrackerApiClient] for a service whose account calls are plain bearer requests to [base] with [headers]: Trakt,
 * MDBList, MyAnimeList. A 401 follows [unauthorized], as the provider's own calls do.
 */
internal class AccountApiClient(
    private val http: TrackerHttp,
    private val credentials: TrackerCredentials,
    private val base: String,
    private val headers: Map<String, String> = emptyMap(),
    private val unauthorized: TrackerHttp.Unauthorized = TrackerHttp.Unauthorized.REFRESH,
) : TrackerApiClient {
    init {
        http.requireAccount(credentials)
    }

    override val service: TrackerService get() = http.service

    override suspend fun get(path: String, query: String): ApiResponse = request(HttpMethod.Get, path, query, null)

    override suspend fun post(path: String, body: ApiBody?, query: String): ApiResponse = request(HttpMethod.Post, path, query, body)

    override suspend fun put(path: String, body: ApiBody?, query: String): ApiResponse = request(HttpMethod.Put, path, query, body)

    override suspend fun delete(path: String, query: String): ApiResponse = request(HttpMethod.Delete, path, query, null)

    private suspend fun request(method: HttpMethod, path: String, query: String, body: ApiBody?): ApiResponse {
        val url = base + apiPath(path) + apiQuery(query).let { if (it.isEmpty()) "" else "?$it" }
        return http.authorized(credentials, unauthorized, method, url, headers, body?.body).toApiResponse()
    }
}

internal fun TrackerHttp.Response.toApiResponse(): ApiResponse = ApiResponse(status, headers, jsonOrNull())

/**
 * [path] when it is a path below a service's API base: `/` and segments of URL path characters, no `.` or `..` segment
 * (also percent-encoded), no query or fragment.
 *
 * @throws IllegalArgumentException for anything else.
 */
internal fun apiPath(path: String): String {
    require(path.startsWith("/") && !path.startsWith("//") && PATH.matches(path)) {
        "an API path is relative to the service's base, without a query or fragment"
    }
    require(path.split('/').none { it.replace("%2e", ".", ignoreCase = true).let { segment -> segment == "." || segment == ".." } }) {
        "an API path has no dot segments"
    }
    return path
}

/** [query] when it is an encoded query string without a fragment. @throws IllegalArgumentException otherwise. */
internal fun apiQuery(query: String): String {
    require(QUERY.matches(query)) { "an API query is encoded, without its '?' or a fragment" }
    return query
}

private val PATH = Regex("""/[A-Za-z0-9._~!$&'()*+,;=:@%/-]*""")
private val QUERY = Regex("""([A-Za-z0-9._~!$&'()*+,;=:@%/-][A-Za-z0-9._~!$&'()*+,;=:@%/?-]*)?""")
