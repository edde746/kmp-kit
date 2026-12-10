package com.edde746.trackers

import kotlin.concurrent.Volatile

/**
 * Receives the library's log lines. Messages name the service, the request's method and path and its status, never a
 * token, a query string, a header or a body.
 */
fun interface TrackerLogger {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    fun log(level: Level, tag: String, message: String, error: Throwable?)
}

/** Where the library logs: [logger], which the app installs once; nothing is logged without one. */
object TrackerLog {
    @Volatile
    var logger: TrackerLogger? = null
}

/** The library's logging calls; messages are built only when a logger is installed. */
internal object Log {
    fun d(tag: String, error: Throwable? = null, message: () -> String) = log(TrackerLogger.Level.DEBUG, tag, error, message)
    fun i(tag: String, error: Throwable? = null, message: () -> String) = log(TrackerLogger.Level.INFO, tag, error, message)
    fun w(tag: String, error: Throwable? = null, message: () -> String) = log(TrackerLogger.Level.WARN, tag, error, message)
    fun e(tag: String, error: Throwable? = null, message: () -> String) = log(TrackerLogger.Level.ERROR, tag, error, message)

    private fun log(level: TrackerLogger.Level, tag: String, error: Throwable?, message: () -> String) {
        TrackerLog.logger?.log(level, tag, message(), error)
    }
}
