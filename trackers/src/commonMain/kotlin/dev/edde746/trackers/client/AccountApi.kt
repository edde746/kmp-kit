package dev.edde746.trackers.client

import dev.edde746.trackers.ApiBody
import dev.edde746.trackers.Log
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import io.ktor.http.HttpMethod
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject

/**
 * The calls of the account behind [credentials] to its service's API at [base], each with [headers]. The token rides
 * the `Authorization` header, never a URL. Any 2xx is success unless a call accepts other statuses.
 */
internal open class AccountApi(
    protected val http: TrackerHttp,
    protected val credentials: TrackerCredentials,
    private val base: String,
    private val headers: Map<String, String> = emptyMap(),
) {
    init {
        http.requireAccount(credentials)
    }

    val service: TrackerService get() = http.service

    val log: Log get() = http.log

    val clock: Clock get() = http.clock

    /** [query] is encoded, without its `?`. */
    open suspend fun request(
        method: HttpMethod,
        path: String,
        query: String = "",
        body: ApiBody? = null,
        accept: (Int) -> Boolean = { TrackerHttp.isOk(it) },
    ): TrackerHttp.Response = http.authorized(credentials, accept = accept) {
        TrackerHttp.Request(method, base + path + if (query.isEmpty()) "" else "?$query", headers, body)
    }

    suspend fun get(path: String, query: String = ""): TrackerHttp.Response = request(HttpMethod.Get, path, query)

    /** [get], `null` for a 404: something the service doesn't know. */
    suspend fun getOrNull(path: String, query: String = ""): TrackerHttp.Response? = orNullIfUnknown { get(path, query) }

    suspend fun post(path: String, body: JsonObject, query: String = "", accept: (Int) -> Boolean = { TrackerHttp.isOk(it) }): TrackerHttp.Response =
        request(HttpMethod.Post, path, query, ApiBody.json(body), accept)

    /** A form: fields left out stay as they are (MyAnimeList's list status). */
    suspend fun put(path: String, fields: List<Pair<String, String>>): TrackerHttp.Response =
        request(HttpMethod.Put, path, body = ApiBody.form(fields))

    suspend fun delete(path: String): TrackerHttp.Response = request(HttpMethod.Delete, path)
}

/** What [call] answers, `null` when it fails with a 404. */
internal inline fun <T : Any> orNullIfUnknown(call: () -> T): T? = try {
    call()
} catch (e: TrackerException.Api) {
    if (e.status == 404) null else throw e
}
