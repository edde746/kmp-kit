package com.edde746.desktop.linux

import org.freedesktop.dbus.spi.transport.ITransportProvider
import java.util.ServiceLoader

/**
 * Fails with [IllegalStateException] naming what is missing when dbus-java isn't on the runtime classpath: the core,
 * or a transport for the session bus's Unix socket. Both come with this library's `linux` feature variant (capability
 * `dev.edde746:desktop-platform-linux`); without the check, the first bus call would end its thread with a
 * NoClassDefFoundError.
 */
internal fun requireDBusJava(what: String) {
    val loader = DBusJavaCheck::class.java.classLoader
    try {
        Class.forName("org.freedesktop.dbus.connections.impl.DBusConnectionBuilder", false, loader)
    } catch (e: ClassNotFoundException) {
        throw IllegalStateException("$what needs dbus-java $DBUS_JAVA (com.github.hypfvieh:dbus-java-core) on the runtime classpath: $ADD", e)
    }
    check(ServiceLoader.load(ITransportProvider::class.java, loader).any()) {
        "$what needs a dbus-java $DBUS_JAVA transport (com.github.hypfvieh:dbus-java-transport-native-unixsocket) on the runtime classpath: $ADD"
    }
}

private object DBusJavaCheck

private const val DBUS_JAVA = "5.2"
private const val ADD = "depend on dev.edde746:desktop-platform with the capability dev.edde746:desktop-platform-linux"
