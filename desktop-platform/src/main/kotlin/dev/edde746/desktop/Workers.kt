package dev.edde746.desktop

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** A daemon thread named [name], as a single-thread executor: the thread a class's native or bus calls run on. */
internal fun worker(name: String): ExecutorService = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }

/** Runs [task] on this worker; false, and nothing runs, once the worker was shut down (a call racing `close`). */
internal fun ExecutorService.offer(task: Runnable): Boolean = try {
    execute(task)
    true
} catch (_: RejectedExecutionException) {
    false
}
