package dev.edde746.trackers.trakt

import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.CatalogItems
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.client.arr
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.objects
import dev.edde746.trackers.client.string
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/**
 * Trakt's related titles of a movie or a series (`GET /movies/{id}/related`, `/shows/{id}/related`): public data,
 * asked with the app's client id alone, so every user has them, with or without a Trakt account. The title is named by
 * its IMDb id; the answer is the first [LIMIT] titles in Trakt's order, as catalog items with a valid IMDb id (one
 * without is left out), with Trakt's poster (`extended=images`, whose URLs come without a scheme). Trakt answers a
 * title it doesn't know with an empty list, as does this.
 *
 * Answers are kept per title for [TTL] (the endpoint's own `Cache-Control: max-age=10800`), the [CAPACITY] most
 * recently used; a failure isn't kept, so the next visit asks again. A 429 here or in [TraktLists] holds both (they
 * share Trakt's unauthenticated quota). One instance per provider ([TraktProvider.related]); safe from any thread.
 */
public class TraktRelated internal constructor(
    private val gate: TraktPublicGate,
    private val timeSource: TimeSource.WithComparableMarks,
) {
    private data class Key(val type: CatalogType, val imdb: String)

    private class Entry(val titles: List<CatalogItem>, val at: ComparableTimeMark)

    /** Least recently used first; guarded by [lock]. */
    private val cache = LinkedHashMap<Key, Entry>()
    private val lock = Mutex()

    /**
     * The titles Trakt relates to the [type] title [imdb]; null when Trakt couldn't be asked (a failure, which is
     * logged, or the hold after a 429) or [imdb] is no IMDb id.
     */
    public suspend fun related(type: CatalogType, imdb: String): List<CatalogItem>? {
        if (CatalogItems.imdb(imdb) == null) return null
        val key = Key(type, imdb)
        lock.withLock {
            cache.remove(key)?.let { entry ->
                if (entry.at.elapsedNow() < TTL) {
                    cache[key] = entry
                    return entry.titles
                }
            }
        }
        val titles = try {
            parse(gate.get("/${kind(type)}/$imdb/related?extended=images&limit=$LIMIT").jsonArray(), type)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException) {
            gate.log.i { "trakt related left out: ${e.message}" }
            return null
        }
        lock.withLock {
            cache[key] = Entry(titles, timeSource.markNow())
            while (cache.size > CAPACITY) cache.remove(cache.keys.first())
        }
        return titles
    }

    internal companion object {
        const val LIMIT = 20
        val TTL: Duration = 3.hours
        const val CAPACITY = 100

        /** Trakt's path segment for a type: movies and series (Trakt's shows). */
        fun kind(type: CatalogType): String = if (type == CatalogType.MOVIE) "movies" else "shows"

        /** A related answer as catalog items of [type]. */
        fun parse(answer: JsonElement?, type: CatalogType): List<CatalogItem> = answer.objects.mapNotNull { item ->
            val imdb = CatalogItems.imdb(item["ids"].obj?.get("imdb").string) ?: return@mapNotNull null
            CatalogItem(
                type = type,
                name = item["title"].string.orEmpty(),
                ids = ExternalIds(imdb = imdb),
                poster = CatalogItems.absoluteUrl(item["images"].obj?.get("poster").arr?.firstOrNull().string),
                year = CatalogItems.year(item["year"].flexibleLong),
            )
        }
    }
}
