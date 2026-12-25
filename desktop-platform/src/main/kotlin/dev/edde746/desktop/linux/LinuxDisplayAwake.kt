package dev.edde746.desktop.linux

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.DialogParent
import dev.edde746.desktop.DisplayAwake

/**
 * Keeps the display awake on Linux, one of two ways:
 * - given the app's window, through its Wayland compositor (an idle inhibitor on the window's surface), which counts
 *   while the window is visible;
 * - without a window, or where the compositor has no idle inhibition, through the desktop's screen saver service on the
 *   D-Bus session bus (`org.freedesktop.ScreenSaver`; a Flatpak may talk to it), which compositors without a desktop
 *   around them (Sway, labwc, river, Wayfire) lack: Inhibit while awake, as `application` for `reason`, UnInhibit with
 *   its cookie after. When a bus call fails (no session bus, no service on it, no answer) nothing is held, logged once;
 *   the next change to awake connects anew.
 *
 * Both drop the request when the connection that made it closes, so [close] and the process's end, however it ends, let
 * the display sleep. Calls run on their own thread.
 *
 * Needs dbus-java at run time (the `linux` feature variant): the constructors throw [IllegalStateException] naming
 * what is missing without it.
 */
public class LinuxDisplayAwake private constructor(implementation: DisplayAwake) : DisplayAwake by implementation {
    /** Through the screen saver service alone. */
    public constructor(application: String, reason: String, log: DesktopLog = DesktopLog.SystemLogger) :
        this(screenSaverInhibitor(application, reason, window = null, log))

    /** Through [window]'s compositor where it can. [close] it before the window goes (before its connection closes). */
    public constructor(application: String, reason: String, window: DialogParent.Wayland, log: DesktopLog = DesktopLog.SystemLogger) :
        this(screenSaverInhibitor(application, reason, window, log))
}
