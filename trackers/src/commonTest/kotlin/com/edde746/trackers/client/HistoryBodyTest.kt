package com.edde746.trackers.client

import com.edde746.trackers.ExternalIds
import com.edde746.trackers.HistoryItem
import com.edde746.trackers.TrackerContext
import com.edde746.trackers.TrackerMediaKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class HistoryBodyTest {
    private fun episode(tvdb: Int, season: Int?, number: Int) =
        TrackerContext("m", "v", TrackerMediaKind.EPISODE, ExternalIds(tvdb = tvdb), season = season, episode = number)

    private fun movie(tmdb: Int) = TrackerContext("m", "v", TrackerMediaKind.MOVIE, ExternalIds(tmdb = tmdb))

    private fun ids(context: TrackerContext): JsonObject = buildJsonObject {
        context.ids.tvdb?.let { put("tvdb", it) }
        context.ids.tmdb?.let { put("tmdb", it) }
    }

    /** An empty id object would reach Trakt or Simkl as `{"ids":{}}`, which fails the whole batch with a 400. */
    @Test
    fun whatTheServiceCantAddressIsLeftOutAndNothingLeftSendsNothing() {
        val at = Instant.parse("2026-01-01T00:00:00Z")
        val items = listOf(HistoryItem(movie(9), at), HistoryItem(episode(1, 1, 1)), HistoryItem(episode(1, null, 1)))
        assertNull(historyBody(items, dated = true) { JsonObject(emptyMap()) })
        assertNull(historyBody(items, dated = true) { null })
        assertEquals<JsonElement?>(
            parse("""{"movies":[{"ids":{"tmdb":9}}],"shows":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":1}]}]}]}"""),
            historyBody(items, dated = false, ids = ::ids),
        )
    }
}
