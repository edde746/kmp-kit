package dev.edde746.trackers.client

import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerMediaKind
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

    private fun address(context: TrackerContext): ItemAddress? {
        val ids = buildJsonObject {
            context.ids.tvdb?.let { put("tvdb", it) }
            context.ids.tmdb?.let { put("tmdb", it) }
        }
        return if (context.isMovie) ItemAddress.Movie(ids) else ItemAddress.Episode(ids, context.season ?: return null, context.episode ?: return null)
    }

    @Test
    fun whatTheServiceCantAddressIsLeftOutAndNothingLeftSendsNothing() {
        val at = Instant.parse("2026-01-01T00:00:00Z")
        val items = listOf(HistoryItem(movie(9), at), HistoryItem(episode(1, 1, 1)), HistoryItem(episode(1, null, 1)))
        assertNull(historyBody(items, dated = true) { null })
        assertEquals<JsonElement?>(
            parse("""{"movies":[{"ids":{"tmdb":9}}],"shows":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":1}]}]}]}"""),
            historyBody(items, dated = false, address = ::address),
        )
    }

    /** Watching something twice is two plays; the same play named twice is one. */
    @Test
    fun playsOfOneItemAtDifferentTimesAllGo() {
        val first = Instant.parse("2026-01-01T00:00:00Z")
        val second = Instant.parse("2026-02-01T00:00:00Z")
        val items = listOf(first, second, first).flatMap { listOf(HistoryItem(movie(9), it), HistoryItem(episode(1, 1, 1), it)) }
        assertEquals<JsonElement?>(
            parse(
                """{"movies":[{"ids":{"tmdb":9},"watched_at":"$first"},{"ids":{"tmdb":9},"watched_at":"$second"}],
                   "shows":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":1,"watched_at":"$first"},{"number":1,"watched_at":"$second"}]}]}]}""",
            ),
            historyBody(items, dated = true, address = ::address),
        )
        assertEquals<JsonElement?>(
            parse("""{"movies":[{"ids":{"tmdb":9}}],"shows":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":1}]}]}]}"""),
            historyBody(items, dated = false, address = ::address),
            "a removal names each once",
        )
    }

    /** Trakt and Simkl echo an unknown show under `shows` and a known show's unknown episode under `episodes`. */
    @Test
    fun aNotFoundEpisodeRejectsThatEpisodeOnly() {
        val items = listOf(HistoryItem(episode(1, 1, 1)), HistoryItem(episode(1, 1, 2)), HistoryItem(episode(1, 2, 1)), HistoryItem(movie(9)))
        fun rejected(answer: String) = notFound(parse(answer) as JsonObject, items, ::address).map { it.context.season to it.context.episode }
        assertEquals(
            listOf<Pair<Int?, Int?>>(1 to 2),
            rejected("""{"not_found":{"episodes":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":2}]}]}]}}"""),
        )
        assertEquals(listOf<Pair<Int?, Int?>>(2 to 1), rejected("""{"not_found":{"seasons":[{"ids":{"tvdb":"1"},"seasons":[{"number":2}]}]}}"""))
        assertEquals(3, rejected("""{"not_found":{"shows":[{"ids":{"tvdb":1}}]}}""").size)
        assertEquals(emptyList(), rejected("""{"not_found":{"movies":[],"shows":[]}}"""))
    }

    /** An echoed show's id is of another kind than an episode's, whatever its number. */
    @Test
    fun anEpisodeNamedByItsOwnIdsIsRejectedByThemAlone() {
        val item = HistoryItem(episode(1, 1, 1))
        val byId = { _: TrackerContext -> ItemAddress.EpisodeById(buildJsonObject { put("tvdb", 1) }) }
        fun rejected(answer: String) = notFound(parse(answer) as JsonObject, listOf(item, item.copy(watchedAt = Instant.DISTANT_PAST)), byId).size
        assertEquals(2, rejected("""{"not_found":{"episodes":[{"ids":{"tvdb":1}}]}}"""))
        assertEquals(0, rejected("""{"not_found":{"episodes":[{"ids":{"tvdb":1},"seasons":[{"number":1,"episodes":[{"number":1}]}]}]}}"""))
        assertEquals(0, rejected("""{"not_found":{"shows":[{"ids":{"tvdb":1}}]}}"""))
        assertEquals(0, rejected("""{"not_found":{"seasons":[{"ids":{"tvdb":1}}]}}"""))
    }
}
