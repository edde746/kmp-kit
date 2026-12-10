package com.edde746.desktop

/**
 * Where this library's log lines go: [java.lang.System.Logger] (the logger `com.edde746.desktop.<tag>`) unless the
 * app sets [sink] to its own log, once, before it uses the library. Lines never hold a secret, a URL or a file's text.
 */
object DesktopLog {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    fun interface Sink {
        fun write(level: Level, tag: String, message: String, error: Throwable?)
    }

    @Volatile
    var sink: Sink = Sink { level, tag, message, error ->
        val logger = System.getLogger("com.edde746.desktop.$tag")
        val systemLevel = when (level) {
            Level.DEBUG -> System.Logger.Level.DEBUG
            Level.INFO -> System.Logger.Level.INFO
            Level.WARN -> System.Logger.Level.WARNING
            Level.ERROR -> System.Logger.Level.ERROR
        }
        if (error == null) logger.log(systemLevel, message) else logger.log(systemLevel, message, error)
    }
}

/** The library's logging calls, written to [DesktopLog.sink]. */
internal object Log {
    fun d(tag: String, error: Throwable? = null, message: () -> String) = write(DesktopLog.Level.DEBUG, tag, error, message)
    fun i(tag: String, error: Throwable? = null, message: () -> String) = write(DesktopLog.Level.INFO, tag, error, message)
    fun w(tag: String, error: Throwable? = null, message: () -> String) = write(DesktopLog.Level.WARN, tag, error, message)
    fun e(tag: String, error: Throwable? = null, message: () -> String) = write(DesktopLog.Level.ERROR, tag, error, message)

    private fun write(level: DesktopLog.Level, tag: String, error: Throwable?, message: () -> String) =
        DesktopLog.sink.write(level, tag, message(), error)
}
