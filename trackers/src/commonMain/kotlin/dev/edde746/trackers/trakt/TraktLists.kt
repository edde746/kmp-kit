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
 * Trakt's public lists, read without a Trakt account: asked with the app's client id alone, as [TraktRelated] is. A
 * list is a [TrackerCatalog.Kind.PUBLIC_LIST] whose id is its numeric Trakt id ([publicList] finds it from a list's
 * URL). It has no rows of its own ([catalogs] is empty): the app names the lists it shows.
 *
 * A 429 here or in [TraktRelated] holds both (they share Trakt's unauthenticated quota), failing as
 * [TrackerException.RateLimited] meanwhile. One instance per provider ([TraktProvider.lists]); safe from any thread.
 */
public class TraktLists internal constructor(private val api: TraktPublicApi) : TrackerCatalogSource {
    override val service: TrackerService get() = TrackerService.TRAKT

    override suspend fun catalogs(): List<TrackerCatalog> = emptyList()

    /**
     * A page of the public list [catalog]: its movies and shows, or only those of its [TrackerCatalog.type], in the
     * list's order.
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
        val response = api.get("/lists/$id/items/$types", "${TraktCatalog.EXTENDED}&page=$page&limit=${TraktCatalog.LIST_LIMIT}")
        return TraktCatalog.paged(response, page) { TraktCatalog.watchlistEntry(it) }
    }

    /**
     * The public list [input] names (a list's URL, `trakt.tv/users/<user>/lists/<slug>` or `trakt.tv/lists/<id>`, a
     * `?id=` parameter, or a bare id), looked up for its numeric id and name. Null when [input] names no list; a slug
     * alone doesn't, for want of its user.
     *
     * @throws TrackerException when Trakt can't be asked or doesn't have it (`Api` with status 404).
     */
    override suspend fun publicList(input: String): TrackerCatalog? {
        val response = api.get(listPath(input) ?: return null)
        val list = response.jsonObject()
        val id = list["ids"].obj?.get("trakt").flexibleLong ?: throw response.unreadable("a list with its id")
        return TrackerCatalog(service, id.toString(), TrackerCatalog.Kind.PUBLIC_LIST, type = null, name = list["name"].string)
    }

    internal companion object {
        /** A bare id, `trakt.tv/lists/<id>` or a `?id=` parameter. */
        private val ID = Regex("""^([0-9]+)$|(?:trakt\.tv/lists/|[?&]id=)([0-9]+)(?:[/?&#]|$)""", RegexOption.IGNORE_CASE)
        private const val SLUG = "[A-Za-z0-9_-][A-Za-z0-9_.-]*"
        private val USER_LIST = Regex("""trakt\.tv/users/($SLUG)/lists/($SLUG)(?:[/?#]|$)""", RegexOption.IGNORE_CASE)

        /** The API path of the list [input] names: a slug is only unique to its user. */
        fun listPath(input: String): String? {
            val text = input.trim()
            ID.find(text)?.let { return "/lists/${it.groupValues[1].ifEmpty { it.groupValues[2] }}" }
            return USER_LIST.find(text)?.let { "/users/${it.groupValues[1]}/lists/${it.groupValues[2]}" }
        }
    }
}
