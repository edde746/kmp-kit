package dev.edde746.desktop

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolFamily
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether the computer is online, for an app that follows the network: checked every few
 * seconds on a daemon thread, online while the system has a route out to the internet, for IPv4 or IPv6. Each check
 * connects a UDP socket to a documentation address (192.0.2.1, 2001:db8::1), which sends nothing: the OS only picks
 * the route, and refuses when there is none (a default route is the usual one). So an adapter that is up with an
 * address but no way out, as Hyper-V's and WSL's vEthernet, Docker's and VMware's are, doesn't keep the app online with
 * the network gone.
 *
 * [report] hears the first answer and each change, on that thread. It hears online again, without an offline between,
 * when the route goes out from another address of the computer (a cable pulled while Wi-Fi is up, a VPN): connections
 * made from the old one may be dead without the system saying so. What it throws goes to [log], and the checks go on.
 * The desktop can't tell a metered network, so it reports none.
 */
public class DesktopNetwork internal constructor(
    private val report: (online: Boolean) -> Unit,
    private val log: DesktopLog,
    private val intervalMillis: Long,
    private val check: () -> Routes,
) : AutoCloseable {
    public constructor(report: (online: Boolean) -> Unit, log: DesktopLog = DesktopLog.SystemLogger) : this(report, log, INTERVAL_MILLIS, ::routes)

    /** Whether there is a way out, and the computer's own [addresses] on it: one per protocol that has one. */
    internal data class Routes(val online: Boolean, val addresses: List<InetAddress>)

    @Volatile
    private var running = true
    private val started = AtomicBoolean()

    private val thread = Thread(::watch, "network-monitor").apply { isDaemon = true }

    /** Starts the checks; a second call, or one after [close], changes nothing. */
    public fun start() {
        if (running && started.compareAndSet(false, true)) thread.start()
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun watch() {
        var last: Routes? = null
        while (running) {
            val routes = check()
            if (routes != last) {
                last = routes
                try {
                    report(routes.online)
                } catch (e: Exception) {
                    log.e(TAG, e) { "the app's network report failed" }
                }
            }
            try {
                Thread.sleep(intervalMillis)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private companion object {
        const val TAG = "network"
        const val INTERVAL_MILLIS = 5_000L
        const val DISCARD_PORT = 9
        val PROBES: List<Pair<ProtocolFamily, InetAddress>> = listOf(
            StandardProtocolFamily.INET to InetAddress.getByName("192.0.2.1"),
            StandardProtocolFamily.INET6 to InetAddress.getByName("2001:db8::1"),
        )

        /**
         * The routes out as they are now; online also when no socket opens to ask (can't tell: the app goes on as
         * online, and requests fail on their own when it isn't).
         */
        fun routes(): Routes {
            var unknown = false
            val addresses = PROBES.mapNotNull { (family, address) ->
                val channel = try {
                    DatagramChannel.open(family)
                } catch (_: UnsupportedOperationException) {
                    return@mapNotNull null // No IPv6 on this computer.
                } catch (_: IOException) {
                    unknown = true
                    return@mapNotNull null
                }
                channel.use {
                    try {
                        it.connect(InetSocketAddress(address, DISCARD_PORT))
                        (it.localAddress as InetSocketAddress).address
                    } catch (_: IOException) {
                        null // No route: "Network is unreachable".
                    }
                }
            }
            return Routes(online = unknown || addresses.isNotEmpty(), addresses)
        }
    }
}
