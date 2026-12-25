package dev.edde746.trackers.client

import dev.edde746.trackers.Log
import dev.edde746.trackers.TrackerCredentials
import dev.edde746.trackers.TrackerLogger
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.CatalogItem
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.parseQueryString
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** A request a scripted service received; [contentType] is its body's, as sent. */
internal class Recorded(val method: String, val url: Url, val headers: Headers, val body: String, val contentType: String? = null) {
    val path: String get() = url.encodedPath

    fun json(): JsonObject = Json.parseToJsonElement(body).jsonObject

    /** A top-level string or number of the JSON body. */
    fun field(name: String): String? = (json()[name] as? JsonPrimitive)?.content

    fun form(): Map<String, String> = parseQueryString(body).entries().associate { it.key to it.value.single() }

    override fun toString(): String = "$method $url $body"
}

/** What a scripted service answers. */
internal class Answer(val status: Int = 200, val body: String = "", val headers: Map<String, String> = emptyMap())

internal fun json(body: String, status: Int = 200, headers: Map<String, String> = emptyMap()) = Answer(status, body, headers)

/**
 * A tracker service scripted from its documented answers: [answer] maps each request to a reply (or throws, for a
 * transport failure), and every request is kept in [requests]. The engine runs on the test scheduler, so request
 * timeouts use virtual time.
 */
internal class ScriptedService(scope: TestScope, private val answer: suspend (Recorded) -> Answer) {
    private val scheduler = scope.testScheduler

    /** How far the time of day is from the test scheduler's: a device's sleep, or a clock set back. */
    var clockShift: Duration = Duration.ZERO
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_790_000_000) + scheduler.currentTime.milliseconds + clockShift
    }
    val requests = ArrayList<Recorded>()

    val client = HttpClient(
        MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    val body = when (val content = request.body) {
                        is TextContent -> content.text
                        is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
                        else -> ""
                    }
                    val recorded = Recorded(request.method.value, request.url, request.headers, body, request.body.contentType?.toString())
                    requests += recorded
                    val reply = answer(recorded)
                    val headers = Headers.build {
                        append(HttpHeaders.ContentType, "application/json")
                        reply.headers.forEach { (k, v) -> append(k, v) }
                    }
                    respond(reply.body, HttpStatusCode.fromValue(reply.status), headers)
                }
            },
        ),
    )

    fun http(service: TrackerService, userAgent: String? = null, logger: TrackerLogger = TrackerLogger.NONE) =
        TrackerHttp(client, service, scheduler.timeSource, MAX_ANSWER_BYTES, userAgent, Log(logger), clock = clock)

    /** The requests to [path], in order. */
    fun to(path: String): List<Recorded> = requests.filter { it.path == path }
}

/** An account's credentials: a 401 swaps [token] for [refreshed], or throws [refreshFailure]. */
internal class FakeCredentials(
    override val service: TrackerService,
    var token: String = "access-1",
    private val refreshed: String = "access-2",
) : TrackerCredentials {
    var refreshes = 0
    var invalidated = false
    var refreshFailure: TrackerException? = null

    override suspend fun accessToken(): String = token

    override suspend fun refreshAfterUnauthorized(rejected: String): String {
        refreshes++
        refreshFailure?.let { throw it }
        token = refreshed
        return token
    }

    override suspend fun invalidate(rejected: String) {
        invalidated = true
    }
}

/** Parses [text] for comparing JSON bodies regardless of formatting. */
internal fun parse(text: String): JsonElement = Json.parseToJsonElement(text)

/** The cap on one answer the tests read with: far above any scripted answer. */
internal const val MAX_ANSWER_BYTES: Long = 32L * 1024 * 1024

/** An item's first id, `imdb` bare and the others as `scheme:id`, for comparing pages. */
internal val CatalogItem.idKey: String?
    get() = ids.imdb ?: ids.tmdb?.let { "tmdb:$it" } ?: anime?.let { a ->
        a.kitsu?.let { "kitsu:$it" } ?: a.mal?.let { "mal:$it" } ?: a.anilist?.let { "anilist:$it" } ?: a.anidb?.let { "anidb:$it" }
    }

/** The lines a library logged, for checking what they leave out. */
internal class RecordingLogger : TrackerLogger {
    val lines = ArrayList<String>()

    override fun log(level: TrackerLogger.Level, message: String) {
        lines += "$level $message"
    }
}
