package dev.edde746.desktop

import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The dialogs of one window, whatever shows them: one at a time, each answered once, all ended by close. */
class FileDialogsTest {
    private val window = DialogParent.Win32(0x5EED)
    private val log = DesktopLog { _, _, _, _ -> }

    /** Records one call's answer: the file, or the failure. */
    private class Answer {
        val result = CompletableFuture<Result<File?>>()
        val answered: (File?) -> Unit = { check(result.complete(Result.success(it))) { "answered twice" } }
        val failed: (IOException) -> Unit = { check(result.complete(Result.failure(it))) { "answered twice" } }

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

    /** A second dialog over a window with one open is refused at once, by any FileDialogs; the window is free once answered. */
    @Test
    fun aWindowShowsOneDialogAtATime() {
        val release = CountDownLatch(1)
        val first = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(first.answered, first.failed) { release.await(); File("first") }
        val second = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(second.answered, second.failed) { File("second") }
        assertIs<DialogAlreadyOpenException>(second.get().exceptionOrNull())
        release.countDown()
        assertEquals(File("first"), first.get().getOrThrow())
        val third = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(third.answered, third.failed) { File("third") }
        assertEquals(File("third"), third.get().getOrThrow())
    }

    /**
     * Closing ends the open dialog: its call fails before close returns and the dialog is cancelled; the window is free
     * again for other dialogs, and the closed ones take no more calls.
     */
    @Test
    fun closeEndsTheOpenDialog() {
        val cancelled = CountDownLatch(1)
        val dialogEnded = CountDownLatch(1)
        val open = Answer()
        val dialogs = FileDialogs(window, Executor(Runnable::run), log)
        dialogs.ask(open.answered, open.failed) { request ->
            request.whenCancelled { cancelled.countDown() }
            cancelled.await()
            File("late").also { dialogEnded.countDown() }
        }
        dialogs.close()
        assertTrue(open.result.isDone, "answered before close returned")
        assertIs<IOException>(open.get().exceptionOrNull())
        assertTrue(cancelled.await(5, TimeUnit.SECONDS), "the dialog was cancelled")
        assertTrue(dialogEnded.await(5, TimeUnit.SECONDS))
        assertFailsWith<IllegalStateException> { dialogs.chooseOpenFile("Open", null, {}, {}) }
        val next = Answer()
        FileDialogs(window, Executor(Runnable::run), log).ask(next.answered, next.failed) { null }
        assertEquals(null, next.get().getOrThrow())
    }
}
