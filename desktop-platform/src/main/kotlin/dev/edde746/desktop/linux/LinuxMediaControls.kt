package dev.edde746.desktop.linux

import dev.edde746.desktop.ArtworkLoader
import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.MediaCommand
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import java.util.concurrent.Executor

/**
 * MPRIS ([MediaSession] on Linux): while a playback shows, the app is `org.mpris.MediaPlayer2.<appId>` on the D-Bus
 * session bus, so the desktop's media controls (KDE's and GNOME's applets, the lock screen, media keys through the
 * desktop, `playerctl`) show what plays and control it. The name is under the app id, as a Flatpak's sandbox lets the
 * app own it (`org.mpris.MediaPlayer2.<app id>` and the names below it) without asking for more.
 *
 * The object `/org/mpris/MediaPlayer2` has the root interface (Identity, Raise; no Quit, no track list) and the Player
 * interface: PlaybackStatus, Metadata (track id, length, title, the subtitle as artist, a track's album, the artwork),
 * Position (extrapolated from the last [MediaState] at its rate while playing, as the spec asks), Rate, MinimumRate,
 * MaximumRate, CanGoNext, CanGoPrevious, CanPlay and CanPause ([MediaState.canPlayPause]), CanSeek; the methods Play,
 * Pause, PlayPause, Stop, Next, Previous, Seek and SetPosition. Rate is writable, as the spec has it: while the state
 * has a [MediaState.speedRange] a write of a speed within it sets the speed ([MediaCommand.SetSpeed]) and 0 pauses, as
 * the spec asks; a speed outside it or not finite fails with an invalid-argument error, and without a range Rate is
 * read-only (a write fails with a property-read-only error; both carry dbus-java's error names,
 * `org.freedesktop.dbus.errors.*`). The others are read-only (a write of Volume fails). As the spec asks, Play
 * and Pause do nothing and PlayPause fails while the state can't play or pause, and Next, Previous, Seek and
 * SetPosition do nothing while it doesn't offer them. Changes go out as PropertiesChanged, and a jump in position (a
 * seek) as Seeked. The name is released when the playback ends ([hide]), so no player lingers on the bus. A second
 * instance on the same bus takes `org.mpris.MediaPlayer2.<appId>.instance<pid>`, as the spec suggests.
 *
 * Through dbus-java (MIT) over the bus's Unix socket; it needs dbus-java at run time (the `linux` feature variant), and
 * the constructor throws [IllegalStateException] naming what is missing without it. Every bus call runs on one thread;
 * commands and Raise ([raise]) run through [dispatcher] ([MediaSession]'s contract). Without a session bus, or with
 * one that refuses both names, the controls stay off for the process, logged once to [log].
 *
 * The artwork URL is never published (see [MediaSession]): its bytes come from the app's [loader] and are published
 * as a private file, so the artwork appears once it has loaded.
 *
 * @param appId the app's id, which its desktop entry is named after (`<appId>.desktop`): the bus name's last part.
 * @param identity the app's name, which the controls show.
 */
public class LinuxMediaControls(
    appId: String,
    identity: String,
    loader: ArtworkLoader,
    raise: () -> Unit,
    dispatcher: Executor = MediaSession.onEventThread,
    log: DesktopLog = DesktopLog.SystemLogger,
) : MediaSession by mprisControls(appId, identity, loader, raise, dispatcher, log)
