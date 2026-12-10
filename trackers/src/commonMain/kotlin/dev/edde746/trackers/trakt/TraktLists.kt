package dev.edde746.trackers.trakt

import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogPage
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.client.flexibleLong
import dev.edde746.trackers.client.obj
import dev.edde746.trackers.client.string

/**
 * Trakt's public lists, read without a Trakt account: asked with the app's client id alone, as [TraktRelated] is
 * (Trakt documents a list's items as "OAuth optional"). A list is a [TrackerCatalog.Kind.PUBLIC_LIST] whose id is its
 * numeric Trakt id ([publicList] finds it from a list's URL). It has no rows of its own ([catalogs] is empty): the
 * app names the lists it shows.
 *
 * A 429 here or in [TraktRelated] holds both (they share Trakt's unauthenticated quota), failing as
 * [TrackerException.RateLimited] meanwhile. One instance per provider ([TraktProvider.lists]); safe from any thread.
 */
public class TraktLists internal constructor(private val gate: TraktPublicGate) : TrackerCatalogSource {
    override val service: TrackerService get() = TrackerService.TRAKT

    override suspend fun catalogs(): List<TrackerCatalog> = emptyList()

    /**
     * A page of the public list [catalog] (docs.trakt.tv/reference/getlistslistitems, `GET /lists/{id}/items/{type}`):
     * its movies and shows, or only those of its [TrackerCatalog.type], in the list's order.
     */
    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage {
        val id = catalog.id.toLongOrNull()?.takeIf { it > 0 }
        if (catalog.kind != TrackerCatalog.Kind.PUBLIC_LIST || id == null) {
            throw TrackerException.Unsupported(service, "${catalog.kind} row")
        }
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val types = when (catalog.type) {
            CatalogType.MOVIE -> "movie"
            CatalogType.SERIES -> "show"
            null -> "movie,show"
        }
        val response = gate.get("/lists/$id/items/$types?${TraktCatalog.EXTENDED}&page=$page&limit=${TraktCatalog.WATCHLIST_LIMIT}")
        return TraktCatalog.paged(response, page) { TraktCatalog.watchlistEntry(it) }
    }

    /**
     * The public list [input] names (a list's URL, `trakt.tv/users/<user>/lists/<slug>` or `trakt.tv/lists/<id>`, a
     * `?id=` parameter, a bare id or slug), looked up with `GET /lists/{id}` (docs.trakt.tv/reference/getlistslist) for
     * its numeric id and name. Null when [input] names no list.
     *
     * @throws TrackerException when Trakt can't be asked or doesn't have it (`Api` with status 404).
     */
    override suspend fun publicList(input: String): TrackerCatalog? {
        val path = listPath(input) ?: return null
        val response = gate.get("/lists/$path")
        val list = response.jsonObject()
        val id = list["ids"].obj?.get("trakt").flexibleLong ?: path.toLongOrNull() ?: throw response.unreadable("a list with its id")
        return TrackerCatalog(service, id.toString(), TrackerCatalog.Kind.PUBLIC_LIST, type = null, name = list["name"].string)
    }

    internal companion object {
        private val QUERY_ID = Regex("""[?&]id=([^&#/]+)""")
        private val LISTS_URL = Regex("""trakt\.tv/lists/([^/?#]+)""", RegexOption.IGNORE_CASE)
        private val USER_LIST_URL = Regex("""trakt\.tv/users/[^/]+/lists/([^/?#]+)""", RegexOption.IGNORE_CASE)
        private val SLUG = Regex("""[A-Za-z0-9_-]+""")

        /**
         * The list id or slug [input] names: a number, a `?id=` parameter, `trakt.tv/lists/<id>`,
         * `trakt.tv/users/<user>/lists/<slug>`, or a bare slug; null for anything else.
         */
        fun listPath(input: String): String? {
            val text = input.trim()
            if (text.isEmpty()) return null
            text.toLongOrNull()?.let { return it.toString() }
            val found = sequenceOf(QUERY_ID, LISTS_URL, USER_LIST_URL).firstNotNullOfOrNull { regex ->
                regex.find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            }
            return (found ?: text).takeIf { SLUG.matches(it) }
        }
    }
}
