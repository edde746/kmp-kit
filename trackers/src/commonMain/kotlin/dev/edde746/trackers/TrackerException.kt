package dev.edde746.trackers

import dev.edde746.trackers.client.TrackerHttp
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.io.IOException

/**
 * A tracker service's failure. Messages carry the service, statuses, categories and exception class names only, never
 * tokens, URLs, response bodies or the text of another exception; the [cause], where there is one, is kept for
 * inspection as it was thrown.
 *
 * A later version may add kinds: a `when` over them needs an `else` branch.
 */
public abstract class TrackerException internal constructor(
    public val service: TrackerService,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /**
     * The failure says nothing about the write itself, so retrying later is right and a queued write keeps its
     * attempts.
     */
    public abstract val transient: Boolean

    /** The service answered [status] outside what the call accepts. 429 and 5xx are transient; 4xx are about the write. */
    public class Api(service: TrackerService, public val status: Int, public val category: ApiFailureCategory? = null) :
        TrackerException(service, "${service.id}: HTTP $status" + (category?.let { ", $it" } ?: "")) {
        override val transient: Boolean get() = status == 429 || status >= 500
    }

    /**
     * The service refused for its rate limits and says when to come back ([retryAfterSeconds], from `Retry-After` or
     * the service's documented wait). A [ServiceChannel] write that met it reports [SendResult.retryAfter].
     */
    public class RateLimited(service: TrackerService, public val retryAfterSeconds: Long? = null) :
        TrackerException(service, "${service.id}: rate limited" + (retryAfterSeconds?.let { ", retry after $it s" } ?: "")) {
        override val transient: Boolean get() = true
    }

    /**
     * The session doesn't work. [permanent]: the service's own verdict that it is dead (a refused refresh, a 401 where
     * tokens don't refresh, no refresh token), or the [TrackerCredentials] no longer have the connection; the
     * connection is to be dropped. Otherwise the refresh endpoint misbehaved (5xx, network) and a later try may work.
     */
    public class Auth(service: TrackerService, message: String, public val status: Int? = null, public val permanent: Boolean) :
        TrackerException(service, "${service.id}: $message" + (status?.let { " (HTTP $it)" } ?: "")) {
        override val transient: Boolean get() = !permanent
    }

    /** The request never got an answer: a timeout ([timedOut]) or a transport error, its [cause]. */
    public class Network(service: TrackerService, cause: Throwable) :
        TrackerException(service, "${service.id}: network (${cause::class.simpleName})", cause) {
        override val transient: Boolean get() = true

        /** No answer came within the request's time limit. */
        public val timedOut: Boolean
            get() = cause is TrackerHttp.RequestTimeout || cause is HttpRequestTimeoutException ||
                cause is ConnectTimeoutException || cause is SocketTimeoutException
    }

    /**
     * The [TrackerCredentials] couldn't give or keep a token: whatever holds the connection's tokens was unreachable or
     * failed, or the service's token endpoint failed behind it. [cause] is the credentials' own failure, which tells
     * the app's reasons apart; the message names only its class. Says nothing about the write.
     */
    public class Credentials(service: TrackerService, cause: Exception) :
        TrackerException(service, "${service.id}: credentials (${cause::class.simpleName})", cause) {
        override val transient: Boolean get() = true
    }

    /** The service can't do this for this item (no rating for that kind, an id it can't take). */
    public class Unsupported(service: TrackerService, what: String) : TrackerException(service, "${service.id}: $what unsupported") {
        override val transient: Boolean get() = false
    }

    /** A sign-in didn't complete: the OAuth relay or the device-code endpoint refused, or the answer was unusable. */
    public class SignIn(service: TrackerService, reason: String) : TrackerException(service, "${service.id}: sign-in failed, $reason") {
        override val transient: Boolean get() = false
    }
}

/** Why an accepted answer still failed. A later version may add categories. */
public class ApiFailureCategory private constructor(private val name: String) {
    override fun toString(): String = name

    public companion object {
        /** AniList answers GraphQL errors in a 200 body. */
        public val GRAPHQL_ERRORS: ApiFailureCategory = ApiFailureCategory("GRAPHQL_ERRORS")

        /** The answer's body isn't what the call reads: not JSON, or JSON without the shape the service documents. */
        public val UNREADABLE: ApiFailureCategory = ApiFailureCategory("UNREADABLE")
    }
}

/**
 * Whether [error] is worth asking again later without counting an attempt: a transient [TrackerException], or a
 * timeout or transport failure a tracker didn't wrap. Everything else is an answer about the write.
 */
public fun isTransientTrackerFailure(error: Throwable): Boolean = when (error) {
    is TrackerException -> error.transient
    is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException, is IOException -> true
    else -> false
}
