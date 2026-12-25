package dev.edde746.desktop

import dev.edde746.desktop.DesktopNetwork.Routes
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopNetworkTest {
    private val cable = InetAddress.getByName("192.168.1.2")
    private val wifi = InetAddress.getByName("192.168.1.3")

    /** A cable pulled while Wi-Fi is up: the computer stays online, and the app still hears that its network changed. */
    @Test
    fun aMoveToAnotherNetworkIsReportedAsOnlineAgain() {
        val checks = ArrayDeque(
            listOf(
                Routes(true, listOf(cable)),
                Routes(true, listOf(cable)),
                Routes(true, listOf(wifi)),
                Routes(false, emptyList()),
                Routes(false, emptyList()),
                Routes(true, listOf(wifi)),
            ),
        )
        val reports = LinkedBlockingQueue<Boolean>()
        DesktopNetwork(reports::add, { _, _, _, _ -> }, intervalMillis = 1) { if (checks.size > 1) checks.removeFirst() else checks.first() }.use { network ->
            network.start()
            assertEquals(listOf(true, true, false, true), List(4) { reports.poll(5, TimeUnit.SECONDS) })
            assertNull(reports.poll(50, TimeUnit.MILLISECONDS))
        }
    }
}
