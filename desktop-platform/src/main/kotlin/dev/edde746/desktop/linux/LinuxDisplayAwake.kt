package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DisplayAwake

/**
 * Keeps the display awake on Linux through the desktop's screen saver service on the D-Bus session bus
 * (`org.freedesktop.ScreenSaver`, which KDE, GNOME and most desktops provide; a Flatpak may talk to it): Inhibit while
 * awake, as [application] for [reason], UnInhibit with its cookie after. The service drops an inhibition when the
 * connection that made it closes, so [close] and the process's end, however it ends, let the display sleep. Bus calls
 * run on their own thread. When one fails (no session bus, no service on it, no answer) nothing is held, logged once to
 * [log]; the next change to awake connects anew.
 *
 * Needs dbus-java at run time (the `linux` feature variant): the constructor throws [IllegalStateException] naming
 * what is missing without it.
 */
public class LinuxDisplayAwake(
    application: String,
    reason: String,
    log: DesktopLog = DesktopLog.SystemLogger,
) : DisplayAwake by screenSaverInhibitor(application, reason, log)
