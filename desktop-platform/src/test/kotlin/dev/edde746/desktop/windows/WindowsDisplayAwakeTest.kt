package dev.edde746.desktop.windows

import org.junit.Assume.assumeTrue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The display requests as Windows lists them (`powercfg /requests`): Windows only, in an elevated process. */
class WindowsDisplayAwakeTest {
    @Test
    fun theDisplayStaysAwakeWhileAnyInstanceWantsIt() {
        assumeTrue("Windows", System.getProperty("os.name").startsWith("Windows"))
        assumeTrue("an elevated process", powercfgRequests() != null)
        val logged = CopyOnWriteArrayList<String>()
        val player = WindowsDisplayAwake { _, _, message, _ -> logged += message }
        val preview = WindowsDisplayAwake { _, _, message, _ -> logged += message }
        try {
            player.keepAwake(true)
            preview.keepAwake(true)
            assertTrue(eventually { threads() == 2 && isRequested() }, "both ask for the display")
            player.close()
            player.keepAwake(true)
            assertTrue(eventually { threads() == 1 }, "a closed instance's thread ends")
            assertTrue(isRequested(), "the preview still wants the display")
            preview.keepAwake(false)
            assertTrue(eventually { !isRequested() }, "nothing wants it")
            preview.keepAwake(true)
            assertTrue(eventually(::isRequested), "the preview wants it again")
        } finally {
            player.close()
            preview.close()
        }
        assertTrue(eventually { threads() == 0 && !isRequested() }, "closing lets the display sleep")
        assertEquals(emptyList(), logged)
    }

    private fun threads(): Int = Thread.getAllStackTraces().keys.count { it.name == "display-awake" }

    /** This process is among the requests: they name its executable. */
    private fun isRequested(): Boolean {
        val executable = ProcessHandle.current().info().command().orElseThrow().substringAfterLast('\\')
        return checkNotNull(powercfgRequests()).contains(executable, ignoreCase = true)
    }

    /** What `powercfg /requests` prints; null when it refuses (this process isn't elevated). */
    private fun powercfgRequests(): String? {
        val process = ProcessBuilder("powercfg", "/requests").redirectErrorStream(true).start()
        val output = process.inputReader().readText()
        return output.takeIf { process.waitFor() == 0 }
    }

    private fun eventually(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(20)
        }
        return true
    }
}
