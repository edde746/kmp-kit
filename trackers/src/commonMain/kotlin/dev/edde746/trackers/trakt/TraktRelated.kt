package dev.edde746.trackers.trakt

import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.CatalogItems
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.client.objects
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val api: TraktPublicApi,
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
            api.get("/${TraktCatalog.pathOf(type)}/$imdb/related", "extended=images&limit=$LIMIT").jsonArray().objects
                .mapNotNull { TraktCatalog.preview(it, type) }
                .filter { it.ids.imdb != null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException) {
            api.log.i { "trakt related left out: ${e.message}" }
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
    }
}
