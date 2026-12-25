package dev.edde746.trackers.client

import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.TrackerContext
import kotlin.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The history body Trakt (`/sync/history`), Simkl (`/sync/history`) and MDBList (`/sync/watched`) share, removals
 * included: `movies` by their ids, episodes under their show's ids as `shows[].seasons[].episodes[]` by number.
 * [ids] names an item on the service, `null` when it can't, which leaves the item out, as is an episode without
 * numbers. With [dated], items carry their `watched_at` ([undatedAt] for one without), and plays of one item at
 * different times all go; the same play named twice goes once. [show] adds the service's own fields to each show entry.
 *
 * `null` when no item is left.
 */
internal fun historyBody(
    items: List<HistoryItem>,
    dated: Boolean,
    undatedAt: Instant? = null,
    show: JsonObjectBuilder.() -> Unit = {},
    ids: (TrackerContext) -> JsonObject?,
): JsonObject? {
    val movies = LinkedHashSet<JsonObject>()
    // Show ids → season → its plays.
    val shows = LinkedHashMap<JsonObject, LinkedHashMap<Int, LinkedHashSet<JsonObject>>>()
    for (item in items) {
        val context = item.context
        val itemIds = ids(context)?.takeIf { it.isNotEmpty() } ?: continue
        val date = if (dated) (item.watchedAt ?: undatedAt)?.toString() else null
        if (context.isMovie) {
            movies += buildJsonObject {
                put("ids", itemIds)
                putIfNotNull("watched_at", date)
            }
            continue
        }
        val season = context.season ?: continue
        val number = context.episode ?: continue
        shows.getOrPut(itemIds) { LinkedHashMap() }.getOrPut(season) { LinkedHashSet() } += buildJsonObject {
            put("number", number)
            putIfNotNull("watched_at", date)
        }
    }
    if (movies.isEmpty() && shows.isEmpty()) return null
    return buildJsonObject {
        if (movies.isNotEmpty()) put("movies", JsonArray(movies.toList()))
        if (shows.isNotEmpty()) put("shows", buildJsonArray {
            for ((showIds, seasons) in shows) add(buildJsonObject {
                put("ids", showIds)
                show()
                put("seasons", buildJsonArray {
                    for ((number, episodes) in seasons) add(buildJsonObject {
                        put("number", number)
                        put("episodes", JsonArray(episodes.toList()))
                    })
                })
            })
        })
    }
}

/**
 * The [items] a write's answer lists under `not_found`, by any of their [ids]. `shows` echoes a show the service
 * doesn't know, with the seasons and episodes sent or with none; `seasons` and `episodes` echo a known show with only
 * what it doesn't have. MDBList documents no shape: an answer that names nothing readable is about the item only when
 * the write had one.
 */
internal fun notFound(answer: JsonObject, items: List<HistoryItem>, ids: (TrackerContext) -> JsonObject?): List<HistoryItem> {
    val notFound = answer["not_found"].obj.orEmpty()
    val movies = notFound["movies"].objects
    val shows = notFound["shows"].objects
    val parts = notFound["seasons"].objects + notFound["episodes"].objects
    val listed = items.filter { item ->
        val context = item.context
        val itemIds = ids(context) ?: return@filter false
        if (context.isMovie) {
            movies.any { sharesId(it, itemIds) }
        } else {
            shows.any { sharesId(it, itemIds) && (it["seasons"] == null || names(it, context)) } ||
                parts.any { sharesId(it, itemIds) && names(it, context) }
        }
    }
    return if (listed.isEmpty() && items.size == 1 && anyNotFound(answer)) items else listed
}

/** Whether [show]'s `seasons` hold [context]'s episode, or its season without naming episodes. */
private fun names(show: JsonObject, context: TrackerContext): Boolean = show["seasons"].objects.any { season ->
    season["number"].flexibleInt == context.season &&
        (season["episodes"] == null || season["episodes"].objects.any { it["number"].flexibleInt == context.episode })
}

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
