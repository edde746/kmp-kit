package dev.edde746.desktop

import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The dialogs of one window, whatever shows them: one at a time, each answered once, all ended by close. */
class FileDialogsTest {
    /** A window of this test's own: dialogs of another test's may still be ending. */
    private val window = DialogParent.Win32(windows.incrementAndGet())
    private val log = DesktopLog { _, _, _, _ -> }

    /** Records one call's answer, the file or the failure, and how many answers came. */
    private class Answer {
        val result = CompletableFuture<Result<File?>>()
        val count = AtomicInteger()
        val answered: (File?) -> Unit = { count.incrementAndGet(); result.complete(Result.success(it)) }
        val failed: (IOException) -> Unit = { count.incrementAndGet(); result.complete(Result.failure(it)) }

        fun get(): Result<File?> = result.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun aFailingDialogAnswersWithAFailure() {
        val answer = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(answer.answered, answer.failed) {
            throw IllegalStateException("the compositor sent no handle for the export")
        }
        assertIs<IllegalStateException>(answer.get().exceptionOrNull()?.cause)
    }

    /** A second dialog over a window with one open is refused at once, by any FileDialogs; the window is free by its answer. */
    @Test
    fun aWindowShowsOneDialogAtATime() {
        val release = CountDownLatch(1)
        val first = Answer()
        val dialogs = FileDialogs(window, Executor(Runnable::run), log)
        dialogs.ask(first.answered, first.failed) { release.await(); File("first") }
        val second = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(second.answered, second.failed) { File("second") }
        assertIs<DialogAlreadyOpenException>(second.get().exceptionOrNull())
        release.countDown()
        assertEquals(File("first"), first.get().getOrThrow())
        val third = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(third.answered, third.failed) { File("third") }
        assertEquals(File("third"), third.get().getOrThrow())
    }

    /** An answer opens the next dialog, on an executor that runs it on the dialog's own thread. */
    @Test
    fun anAnswerOpensTheNextDialogWhereItRuns() = anAnswerOpensTheNextDialog { it.run() }

    /** As above, on one that queues it for a UI thread, which has run it before the submission returns. */
    @Test
    fun anAnswerOpensTheNextDialogOnAUiThread() {
        val ui = Executors.newSingleThreadExecutor()
        try {
            anAnswerOpensTheNextDialog { task -> ui.submit(task).get() }
        } finally {
            ui.shutdown()
        }
    }

    private fun anAnswerOpensTheNextDialog(answers: Executor) {
        val dialogs = FileDialogs(window, answers, log)
        val folder = Answer()
        dialogs.ask({ dialogs.ask(folder.answered, folder.failed) { File("folder") } }, folder.failed) { File("file") }
        assertEquals(File("folder"), folder.get().getOrThrow())
        dialogs.close()
        assertEquals(1, folder.count.get())
    }

    /**
     * Closing with an answer still being handed over and the next dialog already open: it waits for the first and ends
     * the second.
     */
    @Test
    fun closeWaitsForAnAnswerAndEndsTheDialogOpenedMeanwhile() {
        val handing = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val answers = Executor { task ->
            if (Thread.currentThread().name == "Files.dialog") {
                handing.countDown()
                proceed.await()
            }
            task.run()
        }
        val dialogs = FileDialogs(window, answers, log)
        val first = Answer()
        dialogs.ask(first.answered, first.failed) { File("first") }
        assertTrue(handing.await(5, TimeUnit.SECONDS))
        val second = Answer()
        dialogs.ask(second.answered, second.failed) { request ->
            val cancelled = CountDownLatch(1)
            request.whenCancelled { cancelled.countDown() }
            cancelled.await()
            null
        }
        val closing = thread { dialogs.close() }
        assertIs<IOException>(second.get().exceptionOrNull())
        assertWaits(closing)
        assertFalse(first.result.isDone)
        proceed.countDown()
        closing.join(5_000)
        assertFalse(closing.isAlive)
        assertEquals(File("first"), first.get().getOrThrow())
        assertEquals(1, second.count.get())
    }

    /**
     * Closing ends the open dialog: its call fails before close returns and the dialog is cancelled; the window stays
     * taken until the dialog is gone, the dialog's own late answer goes nowhere, and the closed dialogs take no more
     * calls.
     */
    @Test
    fun closeEndsTheOpenDialog() {
        val registered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val gone = CountDownLatch(1)
        val open = Answer()
        val dialogs = FileDialogs(window, Executor(Runnable::run), log)
        dialogs.ask(open.answered, open.failed) { request ->
            request.whenCancelled { cancelled.countDown() }
            registered.countDown()
            gone.await()
            File("late")
        }
        val request = checkNotNull(dialogs.openRequest)
        assertTrue(registered.await(5, TimeUnit.SECONDS))
        dialogs.close()
        assertTrue(open.result.isDone, "answered before close returned")
        assertIs<IOException>(open.get().exceptionOrNull())
        assertEquals(0, cancelled.count, "the dialog was cancelled")

        val meanwhile = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(meanwhile.answered, meanwhile.failed) { null }
        assertIs<DialogAlreadyOpenException>(meanwhile.get().exceptionOrNull())

        gone.countDown()
        request.ended.get(5, TimeUnit.SECONDS)
        assertEquals(1, open.count.get())
        assertFailsWith<IllegalStateException> { dialogs.chooseOpenFile("Open", null, {}, {}) }
        val next = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(next.answered, next.failed) { null }
        assertEquals(null, next.get().getOrThrow())
    }

    /**
     * A dialog that ends the moment it is cancelled (the Windows dialog, the portal's) answers nothing of its own when
     * close cancels it: close claimed the call first, and it fails.
     */
    @Test
    fun aDialogCancelledByCloseFailsRatherThanAnswersNull() {
        val registered = CountDownLatch(1)
        val answer = Answer()
        val dialogs = FileDialogs(window, Executor(Runnable::run), log)
        dialogs.ask(answer.answered, answer.failed) { request ->
            val cancelled = CountDownLatch(1)
            request.whenCancelled { cancelled.countDown() }
            registered.countDown()
            cancelled.await()
            null
        }
        val request = checkNotNull(dialogs.openRequest)
        assertTrue(registered.await(5, TimeUnit.SECONDS))
        dialogs.close()
        request.ended.get(5, TimeUnit.SECONDS)
        assertIs<IOException>(answer.get().exceptionOrNull())
        assertEquals(1, answer.count.get())
    }

    /**
     * A dialog answering as its window's dialogs close: exactly one answer, and it is handed over by the time close
     * returns, even while the dialog's own hand-over is still under way (here an executor slow to take it; close runs
     * on another thread than the one it would block).
     */
    @Test
    fun anAnswerUnderWayIsHandedOverBeforeCloseReturns() {
        val handing = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val answers = Executor { task ->
            if (Thread.currentThread().name == "Files.dialog") {
                handing.countDown()
                proceed.await()
            }
            task.run()
        }
        val answer = Answer()
        val dialogs = FileDialogs(window, answers, log)
        dialogs.ask(answer.answered, answer.failed) { File("chosen") }
        assertTrue(handing.await(5, TimeUnit.SECONDS))
        val closing = thread { dialogs.close() }
        assertWaits(closing)
        proceed.countDown()
        closing.join(5_000)
        assertFalse(closing.isAlive)
        assertEquals(File("chosen"), answer.get().getOrThrow())
        assertEquals(1, answer.count.get())
    }

    /** [closing] gets to where it waits, rather than ending. */
    private fun assertWaits(closing: Thread) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (closing.isAlive && closing.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.onSpinWait()
        assertEquals(Thread.State.WAITING, closing.state)
    }

    private companion object {
        val windows = AtomicLong()
    }
}
