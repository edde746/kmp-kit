package dev.edde746.desktop.linux

import dev.edde746.desktop.ArtworkLoader
import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.MediaCommand
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import java.util.concurrent.Executor

/**
 * MPRIS ([MediaSession] on Linux): while a playback shows, the app is `org.mpris.MediaPlayer2.<appId>` on the D-Bus
 * session bus (a second instance adds `.instance<pid>`), so the desktop's media applets, the lock screen, the media
 * keys and `playerctl` show what plays and control it. That name needs no extra permission in a Flatpak.
 *
 * The desktop can set the speed while the state has a [MediaState.speedRange] (a speed of 0 pauses). The volume is
 * read-only.
 *
 * Needs dbus-java at run time (the `linux` feature variant): without it the constructor throws an
 * [IllegalStateException] naming what is missing. Without a session bus, or when the bus refuses both names, the
 * controls stay off for the process, logged once to [log].
 *
 * @param appId the app's id, which its desktop entry is named after (`<appId>.desktop`).
 * @param identity the app's name, which the controls show.
 * @param raise brings the app's window forward; runs on [dispatcher], as the commands do.
 */
public class LinuxMediaControls(
    appId: String,
    identity: String,
    loader: ArtworkLoader,
    raise: () -> Unit,
    dispatcher: Executor,
    log: DesktopLog = DesktopLog.SystemLogger,
) : MediaSession by mprisControls(appId, identity, loader, raise, dispatcher, log)
