package dev.edde746.trackers.client

import dev.edde746.trackers.EpisodeHistory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.RealtimeScrobble
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerMediaKind
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.trackerProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

/** An episode's own ids in the history writes of the services that take them: Trakt, Simkl and MDBList. */
class EpisodeIdsTest {
    private val at = Instant.parse("2026-09-28T20:00:00Z")
    private val episode = TrackerContext(
        "m", "v", TrackerMediaKind.EPISODE, ExternalIds("tt0944947", 1399, 121361), season = 1, episode = 1,
        episodeIds = ExternalIds("tt1480055", 63056, 3254641),
    )

    private fun TestScope.tracker(service: TrackerService, scripted: ScriptedService) =
        trackerProvider(TrackerSetup(scripted.client, TrackerApp("test-app", "1")), service, clientId = "client-id")
            .tracker(FakeCredentials(service)) as RealtimeScrobble

    @Test
    fun aMarkAndARemovalNameTheEpisodeByItsOwnIds() = runTest {
        for ((service, ids) in listOf(
            TrackerService.TRAKT to """{"imdb":"tt1480055","tmdb":63056,"tvdb":3254641}""",
            TrackerService.SIMKL to """{"tmdb":63056,"tvdb":3254641}""",
            TrackerService.MDBLIST to """{"tmdb":63056,"tvdb":3254641}""",
        )) {
            val scripted = ScriptedService(this) { json("{}", 201) }
            val tracker = tracker(service, scripted) as EpisodeHistory
            val numbered = episode.copy(episode = 2, episodeIds = null)
            tracker.writeHistory(listOf(HistoryItem(episode, at), HistoryItem(numbered, at)), watched = true)
            tracker.writeHistory(listOf(HistoryItem(episode)), watched = false)

            val (mark, removal) = scripted.requests.map { parse(it.body) }
            assertEquals(parse("""[{"ids":$ids,"watched_at":"$at"}]"""), mark.obj!!["episodes"], service.id)
            assertEquals(1, mark.obj!!["shows"].arr!!.size, "${service.id}: one without ids of its own goes by its number")
            assertEquals(parse("""{"episodes":[{"ids":$ids}]}"""), removal, service.id)
        }
    }

    @Test
    fun aScrobbleStaysWithTheNumbers() = runTest {
        val scripted = ScriptedService(this) { json("{}", 201) }
        tracker(TrackerService.TRAKT, scripted).scrobble(episode, ScrobbleState.START, 1.0)
        assertEquals(
            parse("""{"progress":1.0,"show":{"ids":{"imdb":"tt0944947","tmdb":1399,"tvdb":121361}},"episode":{"season":1,"number":1}}"""),
            parse(scripted.requests.single().body),
        )
    }

    /** A batch answers with what to send again; one mark does it itself, as its caller gets no answer. */
    @Test
    fun anEpisodeUnknownByItsIdsIsMarkedByItsNumbers() = runTest {
        val scripted = ScriptedService(this) { request ->
            json(if ("\"episodes\":[{\"ids\"" in request.body) """{"not_found":{"episodes":[{"ids":{"tvdb":3254641}}]}}""" else "{}", 201)
        }
        val tracker = tracker(TrackerService.TRAKT, scripted)
        assertEquals(listOf(episode), (tracker as EpisodeHistory).writeHistory(listOf(HistoryItem(episode, at)), watched = true).map { it.context })
        assertEquals(1, scripted.requests.size)

        tracker.markWatched(episode, at)
        assertEquals(3, scripted.requests.size)
        assertEquals(
            parse("""{"shows":[{"ids":{"imdb":"tt0944947","tmdb":1399,"tvdb":121361},"seasons":[{"number":1,"episodes":[{"number":1,"watched_at":"$at"}]}]}]}"""),
            parse(scripted.requests.last().body),
        )
    }

    /** What an app stored before the field was there, and what it stores for an item without them. */
    @Test
    fun aStoredContextWithoutThemStillReadsAndWritesAsBefore() {
        val stored = """{"metaId":"m","videoId":"v","kind":"EPISODE","ids":{"tvdb":121361},"season":1,"episode":1}"""
        val context = Json.decodeFromString<TrackerContext>(stored)
        assertEquals(TrackerContext("m", "v", TrackerMediaKind.EPISODE, ExternalIds(tvdb = 121361), season = 1, episode = 1), context)
        assertEquals(stored, Json.encodeToString(context))
        assertEquals(episode, Json.decodeFromString<TrackerContext>(Json.encodeToString(episode)))
    }
}
