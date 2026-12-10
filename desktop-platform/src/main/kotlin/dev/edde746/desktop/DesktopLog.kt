package dev.edde746.desktop

/**
 * Where a class of this library writes its log lines: each takes one (`log`), [SystemLogger] unless the app gives its
 * own. Lines never hold a secret, a URL or a file's text.
 *
 * A log that throws never takes the library down: the line and the log's failure go to [SystemLogger] instead.
 */
public fun interface DesktopLog {
    public fun write(level: Level, tag: String, message: String, error: Throwable?)

    public enum class Level { DEBUG, INFO, WARN, ERROR }

    public companion object {
        /** [java.lang.System.Logger]: the logger `dev.edde746.desktop.<tag>`. */
        public val SystemLogger: DesktopLog = DesktopLog { level, tag, message, error ->
            val logger = System.getLogger("dev.edde746.desktop.$tag")
            val systemLevel = when (level) {
                Level.DEBUG -> System.Logger.Level.DEBUG
                Level.INFO -> System.Logger.Level.INFO
                Level.WARN -> System.Logger.Level.WARNING
                Level.ERROR -> System.Logger.Level.ERROR
            }
            if (error == null) logger.log(systemLevel, message) else logger.log(systemLevel, message, error)
        }
    }
}

internal fun DesktopLog.d(tag: String, error: Throwable? = null, message: () -> String) = safely(DesktopLog.Level.DEBUG, tag, error, message)

internal fun DesktopLog.i(tag: String, error: Throwable? = null, message: () -> String) = safely(DesktopLog.Level.INFO, tag, error, message)

internal fun DesktopLog.w(tag: String, error: Throwable? = null, message: () -> String) = safely(DesktopLog.Level.WARN, tag, error, message)

internal fun DesktopLog.e(tag: String, error: Throwable? = null, message: () -> String) = safely(DesktopLog.Level.ERROR, tag, error, message)

/**
 * Writes the line through this log; when it throws, the line and the log's failure go to [DesktopLog.SystemLogger].
 * Only a [DesktopLog.SystemLogger] that throws too (a broken `System.LoggerFinder`) gets out of here.
 */
private fun DesktopLog.safely(level: DesktopLog.Level, tag: String, error: Throwable?, message: () -> String) {
    val text = message()
    try {
        write(level, tag, text, error)
    } catch (failure: Throwable) {
        if (this === DesktopLog.SystemLogger) throw failure
        error?.let(failure::addSuppressed)
        DesktopLog.SystemLogger.write(level, tag, "$text (the app's log failed on this line)", failure)
    }
}

/**
 * Runs [body], a native upcall's (a window procedure, a COM method): what it throws is logged through [log], and the
 * upcall answers [fallback]. Nothing may unwind out of an upcall into native code, which ends the JVM.
 */
internal inline fun <T> upcall(log: DesktopLog, tag: String, what: String, fallback: T, body: () -> T): T = try {
    body()
} catch (failure: Throwable) {
    try {
        log.e(tag, failure) { "$what failed" }
    } catch (unreported: Throwable) {
        // Neither the app's log nor System.Logger took the line, and nothing may leave the upcall: the failure goes
        // unreported, kept with the logger's.
        unreported.addSuppressed(failure)
    }
    fallback
}
