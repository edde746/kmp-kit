package dev.edde746.trackers

import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.client.FakeCredentials
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.client.json
import dev.edde746.trackers.client.toJson
import dev.edde746.trackers.mdblist.MdblistRatings
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.simkl.SimklRatings
import dev.edde746.trackers.trakt.TraktProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An id the app passes in (from its own catalogs, possibly untrusted) reaches a request only in the form its service
 * defines: an IMDb id as `tt` and digits, numbers as numbers, a slug as one encoded path segment. Anything else is
 * left out before a request is made.
 */
class RequestIdsTest {
    private val malformed = listOf("tt0111161/../../users/me", "tt0111161?x=1", "tt0111161#", "../users/me", "nm0000136", "tt", " ", "")

    private fun trakt(service: ScriptedService) = TraktProvider(service.http(TrackerService.TRAKT), "client-id", null) { 1_790_000_000 }

    @Test
    fun aMalformedImdbIdCountsAsNoId() {
        for (imdb in malformed) {
            val ids = ExternalIds(imdb = imdb)
            assertTrue(ids.isEmpty, imdb)
            assertEquals(JsonObject(emptyMap()), ids.toJson(), imdb)
            assertNull(MdblistRatings.lookupPath(RatingTitle(true, ids)), imdb)
            assertNull(SimklRatings.redirectQuery(RatingTitle(true, ids)), imdb)
            // The next id takes its place.
            assertEquals("/tmdb/movie/278", MdblistRatings.lookupPath(RatingTitle(true, ids.copy(tmdb = 278))), imdb)
        }
        assertEquals("/imdb/movie/tt0111161", MdblistRatings.lookupPath(RatingTitle(true, ExternalIds(imdb = "tt0111161"))))
    }

    @Test
    fun traktScoresAskOnlyByAWellFormedId() = runTest {
        val service = ScriptedService(this) { request ->
            if (request.path.startsWith("/search/")) {
                json("""[{"type":"movie","movie":{"ids":{"trakt":12601}}}]""")
            } else {
                json("""{"rating":8.5,"votes":100}""")
            }
        }
        val ratings = trakt(service).ratings(FakeCredentials(TrackerService.TRAKT))
        for (imdb in malformed) ratings.ratings(RatingTitle(movie = true, ids = ExternalIds(imdb = imdb)))
        assertEquals(emptyList(), service.requests, "nothing asked without a usable id")

        ratings.ratings(RatingTitle(movie = true, ids = ExternalIds(imdb = "../users/me", tmdb = 20526)))
        ratings.ratings(RatingTitle(movie = true, ids = ExternalIds(tmdb = 1), traktSlug = ".."))
        ratings.ratings(RatingTitle(movie = false, ids = ExternalIds(), traktSlug = "a/b?c"))
        ratings.ratings(RatingTitle(movie = true, ids = ExternalIds(), trakt = -4))
        assertEquals(
            listOf("/search/tmdb/20526", "/movies/12601/ratings", "/search/tmdb/1", "/movies/12601/ratings", "/shows/a%2Fb%3Fc/ratings"),
            service.requests.map { it.url.encodedPath },
        )
    }

    @Test
    fun aTraktPublicListIsPagedByItsPositiveNumberOnly() = runTest {
        val service = ScriptedService(this) { json("[]") }
        val lists = trakt(service).lists
        for (id in listOf("-42", "0", "42/../x", "best-picture")) {
            assertFailsWith<TrackerException.Unsupported>(id) {
                lists.page(TrackerCatalog(TrackerService.TRAKT, id, TrackerCatalog.Kind.PUBLIC_LIST, type = null), null)
            }
        }
        assertEquals(emptyList(), service.requests)
    }

    @Test
    fun theTraktActivationLinkCarriesTheCodeAsOneSegment() = runTest {
        val service = ScriptedService(this) {
            json("""{"device_code":"dc","user_code":"AB/../CD","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":5}""")
        }
        assertEquals("https://trakt.tv/activate/AB%2F..%2FCD", trakt(service).signIn.requestCode().verificationUrlComplete)
    }
}
