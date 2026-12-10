package com.edde746.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What artwork the OS gets from the app's loader: within the size cap and the deadline, and none it no longer wants. */
class ArtworkLoadTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val log = DesktopLog { _, _, message, _ -> lines += message }
    private val url = "https://media.example/art/1?token=secret-token"

    @Test
    fun theLoaderIsToldTheCapAndAnArtworkOverItIsDropped() = runBlocking {
        var cap = 0
        assertNull(ArtworkLoader { _, maxBytes -> cap = maxBytes; null }.loadBounded(url, log, "test"))
        assertEquals(MAX_ARTWORK_BYTES, cap, "8 MiB by default")
        assertContentEquals(byteArrayOf(1, 2, 3), ArtworkLoader { _, _ -> byteArrayOf(1, 2, 3) }.loadBounded(url, log, "test", maxBytes = 4))
        assertNull(ArtworkLoader { _, _ -> ByteArray(5) }.loadBounded(url, log, "test", maxBytes = 4), "over the cap")
        assertNull(ArtworkLoader { _, _ -> ByteArray(0) }.loadBounded(url, log, "test"), "no bytes: no artwork")
    }

    @Test
    fun aSlowLoaderIsCutOffAtTheDeadline() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        val slow = ArtworkLoader { _, _ ->
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        assertNull(slow.loadBounded(url, log, "test", deadlineMillis = 50))
        assertTrue(stopped.isCompleted, "the load is cancelled, not left running")
    }

    @Test
    fun aFailedLoadGivesNoArtworkAndLogsNoUrl() = runBlocking {
        assertNull(ArtworkLoader { u, _ -> throw java.io.IOException("GET $u failed") }.loadBounded(url, log, "test"))
        assertTrue(lines.isNotEmpty())
        assertFalse(lines.any { "secret-token" in it || "media.example" in it }, "logged: $lines")
    }

    @Test
    fun anArtworkNoLongerWantedStopsLoading() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val loader = ArtworkLoader { _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        val fetch = launch { loader.loadBounded(url, log, "test") }
        started.await()
        fetch.cancelAndJoin()
        assertTrue(stopped.isCompleted)
    }
}
