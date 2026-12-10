package com.edde746.trackers

import kotlin.concurrent.Volatile

/**
 * Receives one provider's (or [ServiceChannel]'s) log lines; the app passes it in [TrackerSetup.logger]. A line names
 * the service, a request's method and path (never its query) and status, and the app's own ids of the items a write is
 * about ([TrackerContext.videoId]). It never carries a token, a device code's user code, a header, a body, a server's
 * error text or an exception's message.
 *
 * Called on the thread of the library call that logs. A logger that throws loses that line and is not called again by
 * the provider or channel it was given to; the library call goes on.
 */
public fun interface TrackerLogger {
    public enum class Level { DEBUG, INFO, WARN, ERROR }

    public fun log(level: Level, message: String)

    public companion object {
        /** Logs nothing: the default. */
        public val NONE: TrackerLogger = TrackerLogger { _, _ -> }
    }
}

/** The library's logging calls through [logger]; messages are built only when there is one. */
internal class Log(private val logger: TrackerLogger) {
    @Volatile
    private var failed = false

    fun d(message: () -> String) = log(TrackerLogger.Level.DEBUG, message)

    fun i(message: () -> String) = log(TrackerLogger.Level.INFO, message)

    fun w(message: () -> String) = log(TrackerLogger.Level.WARN, message)

    fun e(message: () -> String) = log(TrackerLogger.Level.ERROR, message)

    private inline fun log(level: TrackerLogger.Level, message: () -> String) {
        if (logger === TrackerLogger.NONE || failed) return
        try {
            logger.log(level, message())
        } catch (e: Exception) {
            // The app's logger is broken: logging must not fail a write or end the channel's sends, so it is dropped.
            failed = true
        }
    }
}
