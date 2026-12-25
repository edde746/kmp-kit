package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DialogParent
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.offer
import dev.edde746.desktop.w
import dev.edde746.desktop.worker
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * [LinuxDisplayAwake] once dbus-java is known to be there. [LinuxDisplayAwake] itself names no dbus-java type: a class
 * that names one fails to load without dbus-java (NoClassDefFoundError) before its own code could check.
 */
internal fun screenSaverInhibitor(application: String, reason: String, window: DialogParent.Wayland?, log: DesktopLog): DisplayAwake {
    requireDBusJava("LinuxDisplayAwake")
    return ScreenSaverInhibitor(application, reason, window?.let(::WaylandIdleInhibitor), log)
}

/** [LinuxDisplayAwake]'s implementation: through the [compositor] where it can, else over dbus-java. */
internal class ScreenSaverInhibitor(
    private val application: String,
    private val reason: String,
    private val compositor: WaylandIdleInhibitor?,
    private val log: DesktopLog,
) : DisplayAwake {
    private val thread = worker("screensaver")

    // The screensaver thread's state.
    private var connection: DBusConnection? = null
    private var screenSaver: ScreenSaver? = null
    private var cookie: UInt32? = null
    private var asked = false
    private var failing = false

    /**
     * Only a change is a bus call: an app that repeats itself on every frame doesn't ask a missing service each time.
     */
    override fun keepAwake(awake: Boolean) {
        thread.offer {
            if (awake == asked) return@offer
            asked = awake
            if (compositor != null && askCompositor(compositor, awake)) return@offer
            try {
                if (awake) {
                    cookie = (screenSaver ?: connect()).Inhibit(application, reason)
                    failing = false
                } else {
                    cookie?.let { screenSaver?.UnInhibit(it) }
                    cookie = null
                }
            } catch (e: DBusException) {
                failed(e)
            } catch (e: DBusExecutionException) {
                failed(e)
            }
        }
    }

    override fun close() {
        if (!thread.offer(::disconnect)) return
        thread.shutdown()
        thread.awaitTermination(3, TimeUnit.SECONDS)
        // Here, not on the thread, which a bus that hangs still holds: the window's connection may go once this returns.
        compositor?.close()
    }

    /** Whether [compositor] took the change; the screen saver service is asked where it can't. */
    private fun askCompositor(compositor: WaylandIdleInhibitor, awake: Boolean): Boolean = try {
        compositor.keepAwake(awake)
    } catch (e: IOException) {
        log.w(TAG, e) { "the compositor didn't answer" }
        false
    }

    private fun connect(): ScreenSaver {
        val bus = DBusConnectionBuilder.forSessionBus().withShared(false).build().also { connection = it }
        return bus.getRemoteObject(SERVICE, OBJECT_PATH, ScreenSaver::class.java).also { screenSaver = it }
    }

    /** Drops the connection, and any inhibition with it: one the service took without its answer getting here too. */
    private fun failed(e: Exception) {
        if (!failing) log.w(TAG, e) { "$SERVICE on the D-Bus session bus failed: the display may sleep" }
        failing = true
        disconnect()
    }

    private fun disconnect() {
        try {
            connection?.close()
        } catch (e: Exception) {
            log.w(TAG, e) { "screen saver connection close failed" }
        }
        connection = null
        screenSaver = null
        cookie = null
    }

    private companion object {
        const val TAG = "ScreenSaver"
        const val SERVICE = "org.freedesktop.ScreenSaver"
        const val OBJECT_PATH = "/org/freedesktop/ScreenSaver"
    }
}

/** The freedesktop.org idle inhibition interface. */
@Suppress("FunctionName")
@DBusInterfaceName("org.freedesktop.ScreenSaver")
internal interface ScreenSaver : DBusInterface {
    fun Inhibit(applicationName: String, reason: String): UInt32
    fun UnInhibit(cookie: UInt32)
}
