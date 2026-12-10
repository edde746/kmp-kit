package com.edde746.desktop

import org.junit.Assume.assumeFalse
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.Timer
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
}
