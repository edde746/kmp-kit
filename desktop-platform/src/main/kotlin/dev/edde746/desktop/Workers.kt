package dev.edde746.desktop

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor

/** A daemon thread named [name], as a single-thread executor: the thread a class's native or bus calls run on. */
internal fun worker(name: String): ExecutorService = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }

/** A [worker] that also runs tasks after a delay; one cancelled before it runs doesn't hold up the worker's shutdown. */
internal fun scheduledWorker(name: String): ScheduledExecutorService =
    ScheduledThreadPoolExecutor(1) { Thread(it, name).apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }

/** Runs [task] on this worker; false, and nothing runs, once the worker was shut down (a call racing `close`). */
internal fun ExecutorService.offer(task: Runnable): Boolean = try {
    execute(task)
    true
} catch (_: RejectedExecutionException) {
    false
}
