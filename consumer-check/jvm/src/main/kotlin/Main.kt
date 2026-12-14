package consumer.jvm

import dev.edde746.desktop.DisplayAwake
import dev.edde746.focus.FocusMemory
import dev.edde746.touch.WaylandTouch
import dev.edde746.trackers.TrackerService
import consumer.jvm.strings.T

fun main() {
    check(T.title == "Consumer") { T.title }
    check(T.items(1) == "1 item") { T.items(1) }
    check(T.items(2) == "2 items") { T.items(2) }
    check(T.locale == "en")
    // desktop-platform's linux feature brings dbus-java and its unix socket transport.
    Class.forName("org.freedesktop.dbus.connections.impl.DBusConnection")
    Class.forName("org.freedesktop.dbus.transport.jre.NativeTransportProvider")
    // The libraries' classes load from the published jars.
    val classes = listOf(DisplayAwake::class, FocusMemory::class, WaylandTouch::class).joinToString("; ") { it.simpleName.orEmpty() }
    println("strings ok; ${TrackerService.TRAKT.id}; $classes")
}
