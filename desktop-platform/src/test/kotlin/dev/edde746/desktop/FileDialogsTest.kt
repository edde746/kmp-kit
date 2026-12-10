package dev.edde746.desktop

import org.junit.Assume.assumeFalse
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.Timer
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileDialogsTest {
    /**
     * The save dialog's modal loop runs in an AWT event of its own, after the event that asked for it: inside the
     * caller's (a coroutine Compose's UI dispatcher is flushing), its nested frames flush that dispatcher again.
     */
    @Test
    fun theSaveDialogShowsAfterTheEventThatAskedForIt() {
        assumeFalse("no display", GraphicsEnvironment.isHeadless())
        val order = mutableListOf<String>()
        val answered = CountDownLatch(1)
        val parent = JFrame()
        try {
            EventQueue.invokeAndWait {
                // Cancels the dialog once it shows.
                Timer(50) { event ->
                    val dialog = Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing } ?: return@Timer
                    (event.source as Timer).stop()
                    (dialog.contentPane.components.single() as JFileChooser).cancelSelection()
                }.start()
                FileDialogs(portalParent = { "" }).chooseSaveFile(parent, "export.json", FileType("JSON", "json"), answered = { file ->
                    order += "answered $file"
                    answered.countDown()
                }, failed = { order += "failed" })
                order += "returned"
            }
            assertTrue(answered.await(30, TimeUnit.SECONDS), "the dialog never answered")
            assertEquals(listOf("returned", "answered null"), order)
        } finally {
            EventQueue.invokeAndWait(parent::dispose)
        }
    }

    @Test
    fun anOpenDialogOfATypeListsThatTypesFiles() {
        assumeFalse("no display", GraphicsEnvironment.isHeadless())
        val filters = LinkedBlockingQueue<Any>()
        val answered = CountDownLatch(1)
        val parent = JFrame()
        try {
            EventQueue.invokeAndWait {
                Timer(50) { event ->
                    val dialog = Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing } ?: return@Timer
                    (event.source as Timer).stop()
                    val chooser = dialog.contentPane.components.single() as JFileChooser
                    filters += chooser.fileFilter
                    chooser.cancelSelection()
                }.start()
                FileDialogs(portalParent = { "" }).chooseOpenFile(parent, answered = { answered.countDown() }, failed = {}, type = FileType("Fonts", listOf("ttf", "otf")))
            }
            assertTrue(answered.await(30, TimeUnit.SECONDS), "the dialog never answered")
            val filter = filters.single() as FileNameExtensionFilter
            assertEquals("Fonts", filter.description)
            assertEquals(listOf("ttf", "otf"), filter.extensions.toList())
        } finally {
            EventQueue.invokeAndWait(parent::dispose)
        }
    }
}
