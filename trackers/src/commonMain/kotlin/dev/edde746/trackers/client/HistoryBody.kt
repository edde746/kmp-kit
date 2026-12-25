package dev.edde746.trackers.client

import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.TrackerContext
import kotlin.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How a service names one item, in a history write and in a scrobble: by [ids] and an episode's numbers. */
internal sealed interface ItemAddress {
    val ids: JsonObject

    class Movie(override val ids: JsonObject) : ItemAddress

    /** An episode by its show and [season]; [numbering] is the service's flag for whose numbers these are. */
    class Episode(override val ids: JsonObject, val season: Int, val number: Int, val numbering: String? = null) : ItemAddress

    /** An episode by its own ids. */
    class EpisodeById(override val ids: JsonObject) : ItemAddress

    /** An episode by its anime list entry, which has no seasons (Simkl). */
    class AnimeEpisode(override val ids: JsonObject, val number: Int) : ItemAddress
}

/**
 * The history body Trakt (`/sync/history`), Simkl (`/sync/history`) and MDBList (`/sync/watched`) share, removals
 * included: `movies` by their ids, episodes by their own as `episodes[]` or under their show's as
 * `shows[].seasons[].episodes[]` by number, and an anime list entry's as `anime[].episodes[]`. [address] names an item
 * on the service, `null` when it can't, which leaves the item out. With [dated], items carry their `watched_at`
 * ([undatedAt] for one without), and plays of one item at different times all go; the same play named twice goes once.
 *
 * `null` when no item is left.
 */
internal fun historyBody(
    items: List<HistoryItem>,
    dated: Boolean,
    undatedAt: Instant? = null,
    address: (TrackerContext) -> ItemAddress?,
): JsonObject? {
    val movies = LinkedHashSet<JsonObject>()
    val episodesById = LinkedHashSet<JsonObject>()
    // The show's ids and numbering → season → its plays.
    val shows = LinkedHashMap<JsonObject, LinkedHashMap<Int, LinkedHashSet<JsonObject>>>()
    val anime = LinkedHashMap<JsonObject, LinkedHashSet<JsonObject>>()
    for (item in items) {
        val named = address(item.context) ?: continue
        val date = if (dated) (item.watchedAt ?: undatedAt)?.toString() else null
        fun play(number: Int) = buildJsonObject {
            put("number", number)
            putIfNotNull("watched_at", date)
        }
        fun play(ids: JsonObject) = buildJsonObject {
            put("ids", ids)
            putIfNotNull("watched_at", date)
        }
        when (named) {
            is ItemAddress.Movie -> movies += play(named.ids)
            is ItemAddress.EpisodeById -> episodesById += play(named.ids)
            is ItemAddress.Episode -> {
                val show = buildJsonObject {
                    put("ids", named.ids)
                    if (named.numbering != null) put(named.numbering, true)
                }
                shows.getOrPut(show) { LinkedHashMap() }.getOrPut(named.season) { LinkedHashSet() } += play(named.number)
            }
            is ItemAddress.AnimeEpisode ->
                anime.getOrPut(buildJsonObject { put("ids", named.ids) }) { LinkedHashSet() } += play(named.number)
        }
    }
    if (movies.isEmpty() && episodesById.isEmpty() && shows.isEmpty() && anime.isEmpty()) return null
    return buildJsonObject {
        if (movies.isNotEmpty()) put("movies", JsonArray(movies.toList()))
        if (episodesById.isNotEmpty()) put("episodes", JsonArray(episodesById.toList()))
        if (shows.isNotEmpty()) put("shows", buildJsonArray {
            for ((show, seasons) in shows) add(JsonObject(show + ("seasons" to buildJsonArray {
                for ((number, episodes) in seasons) add(buildJsonObject {
                    put("number", number)
                    put("episodes", JsonArray(episodes.toList()))
                })
            })))
        })
        if (anime.isNotEmpty()) put("anime", buildJsonArray {
            for ((entry, episodes) in anime) add(JsonObject(entry + ("episodes" to JsonArray(episodes.toList()))))
        })
    }
}

/**
 * The [items] a write's answer lists under `not_found`, by any of the ids [address] names them by. `shows` echoes a
 * show the service doesn't know, with the seasons and episodes sent or with none; `seasons` and `episodes` echo a known
 * show with only what it doesn't have, and an episode named by its own ids comes back with them alone. An anime list
 * entry comes back in the same groups, a known one with its episodes under a season although they were sent without one
 * (api.simkl.org/api-reference/simkl/remove-from-history). MDBList documents no shape: an answer that names nothing
 * readable is about the item only when the write had one.
 */
internal fun notFound(answer: JsonObject, items: List<HistoryItem>, address: (TrackerContext) -> ItemAddress?): List<HistoryItem> {
    val notFound = answer["not_found"].obj.orEmpty()
    val movies = notFound["movies"].objects
    val shows = notFound["shows"].objects
    val parts = notFound["seasons"].objects + notFound["episodes"].objects
    val listed = items.filter { item ->
        when (val named = address(item.context)) {
            null -> false
            is ItemAddress.Movie -> movies.any { sharesId(it, named.ids) }
            is ItemAddress.Episode ->
                shows.any { sharesId(it, named.ids) && (it["seasons"] == null || names(it, named)) } ||
                    parts.any { sharesId(it, named.ids) && names(it, named) }
            // A show's or season's id may be the same number.
            is ItemAddress.EpisodeById -> notFound["episodes"].objects.any { isBare(it) && sharesId(it, named.ids) }
            is ItemAddress.AnimeEpisode -> (shows + parts).any { sharesId(it, named.ids) && names(it, named) }
        }
    }
    return if (listed.isEmpty() && anyNotFound(answer)) listOfNotNull(onlySent(items, address)) else listed
}

/** The one of [items] that went out, `null` when several did: what [address] can't name was left out. */
private fun onlySent(items: List<HistoryItem>, address: (TrackerContext) -> ItemAddress?): HistoryItem? =
    items.singleOrNull { address(it.context) != null }

/**
 * The episodes among [items] that a removal's [errors] name by their own ids (MDBList, which documents no more of an
 * error than that). An error whose id another kind of item was sent with too is about either, so it counts for none;
 * one that names nothing readable is about the item only when the write had one.
 */
internal fun unknownEpisodes(errors: JsonArray, items: List<HistoryItem>, address: (TrackerContext) -> ItemAddress?): List<HistoryItem> {
    val (episodes, others) = items.partition { address(it.context) is ItemAddress.EpisodeById }
    val otherIds = others.mapNotNull { address(it.context)?.ids }
    val named = errors.objects.mapNotNull { error -> error.takeIf { it["ids"].obj != null } ?: error["episode"].obj }
        .filter { error -> isBare(error) && otherIds.none { sharesId(error, it) } }
    val listed = episodes.filter { item -> named.any { sharesId(it, address(item.context)!!.ids) } }
    return if (listed.isEmpty() && errors.isNotEmpty()) listOfNotNull(onlySent(items, address)?.takeIf { it in episodes }) else listed
}

/** Whether an echoed [entry] is the item its ids name, rather than a show around what is meant. */
private fun isBare(entry: JsonObject): Boolean = entry["seasons"] == null && entry["episodes"] == null

/** Whether [show]'s `seasons` hold [episode], or its season without naming episodes. */
private fun names(show: JsonObject, episode: ItemAddress.Episode): Boolean = show["seasons"].objects.any { season ->
    season["number"].flexibleInt == episode.season && (season["episodes"] == null || holds(season, episode.number))
}

/** Whether [entry] holds [episode], in a season or without one, or names no episodes at all. */
private fun names(entry: JsonObject, episode: ItemAddress.AnimeEpisode): Boolean =
    entry["seasons"] == null && entry["episodes"] == null ||
        holds(entry, episode.number) || entry["seasons"].objects.any { holds(it, episode.number) }

private fun holds(parent: JsonObject, number: Int): Boolean = parent["episodes"].objects.any { it["number"].flexibleInt == number }

/**
 * Whether a list write's answer says the service didn't know something it was sent: a `not_found` that is a count above
 * zero (MDBList's watchlist), or whose groups hold an entry (Trakt and Simkl list the items) or such a count.
 */
internal fun anyNotFound(answer: JsonObject): Boolean {
    val notFound = answer["not_found"]
    return (notFound.obj?.values ?: listOf(notFound)).any { it.arr?.isNotEmpty() == true || (it.flexibleLong ?: 0) > 0 }
}

/** The [listed] entry's `ids` and [sent] carry one id scheme with the same value (a number or a string): one title. */
private fun sharesId(listed: JsonObject, sent: JsonObject): Boolean {
    val ids = listed["ids"].obj ?: return false
    return sent.any { (key, value) -> idValue(value)?.let { it == idValue(ids[key]) } == true }
}

private fun idValue(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
