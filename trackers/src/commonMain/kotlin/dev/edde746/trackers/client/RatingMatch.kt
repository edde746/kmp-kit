package dev.edde746.trackers.client

import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The `/sync/ratings` helpers Trakt, Simkl and MDBList share: reading the entries of a list of the user's ratings and
 * telling which is a title's. Scores are 1–10 on all three, the app's own scale.
 */
internal object RatingMatch {
    /** The `/sync/ratings/<list>` name for [kind]. */
    fun listName(kind: RatingKind): String = when (kind) {
        RatingKind.MOVIE -> "movies"
        RatingKind.SHOW -> "shows"
        RatingKind.SEASON -> "seasons"
        RatingKind.EPISODE -> "episodes"
    }

    /**
     * The rating of a [kind] list's [entry], `null` when it names nothing or no score. Season and episode rows may carry
     * their show inline (`season.show` / `episode.show`) instead of as a sibling `show`; the inline form wins.
     */
    fun rated(kind: RatingKind, entry: JsonObject): RatedTitle? {
        val score = score(entry["rating"]) ?: return null
        val part = when (kind) {
            RatingKind.MOVIE, RatingKind.SHOW -> null
            RatingKind.SEASON -> entry["season"].obj ?: return null
            RatingKind.EPISODE -> entry["episode"].obj ?: return null
        }
        val ids = nestedIds(if (kind == RatingKind.MOVIE) entry["movie"] else part?.get("show") ?: entry["show"]) ?: return null
        return when (kind) {
            RatingKind.MOVIE, RatingKind.SHOW -> RatedTitle(ids, score)
            RatingKind.SEASON -> RatedTitle(ids, score, season = part?.get("number").flexibleInt ?: return null)
            RatingKind.EPISODE ->
                RatedTitle(ids, score, part?.get("season").flexibleInt ?: return null, part?.get("number").flexibleInt ?: return null)
        }
    }

    /**
     * The `/sync/ratings` (add) or `/sync/ratings/remove` body for [target] under [ids]; no [rating] makes a removal.
     * Seasons and episodes nest under their show; [target] has the numbers its kind needs.
     */
    fun body(target: RatingTarget, ids: JsonObject, rating: Int? = null): JsonObject = buildJsonObject {
        putJsonArray(if (target.kind == RatingKind.MOVIE) "movies" else "shows") {
            addJsonObject {
                put("ids", ids)
                if (target.kind == RatingKind.MOVIE || target.kind == RatingKind.SHOW) {
                    putIfNotNull("rating", rating)
                } else {
                    putJsonArray("seasons") {
                        addJsonObject {
                            put("number", target.season)
                            if (target.kind == RatingKind.SEASON) {
                                putIfNotNull("rating", rating)
                            } else {
                                putJsonArray("episodes") {
                                    addJsonObject {
                                        put("number", target.episode)
                                        putIfNotNull("rating", rating)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** The `ids` object of a rating entry's media node (`movie`, `show`). */
    fun nestedIds(value: JsonElement?): JsonObject? = value.obj?.get("ids").obj

    /**
     * Whether any local id equals the remote one of the same name, as a string or as a number. Simkl's own id decides
     * alone where both have it: Simkl files an anime's seasons apart, all with their show's other ids.
     */
    fun idsMatch(remote: JsonObject?, local: JsonObject): Boolean {
        if (remote == null) return false
        val simkl = remote["simkl"].flexibleLong
        val localSimkl = local["simkl"].flexibleLong
        if (simkl != null && localSimkl != null) return simkl == localSimkl
        for ((key, localValue) in local) {
            val remoteValue = remote[key] ?: continue
            val localString = localValue.string
            if (localString != null && (remoteValue as? JsonPrimitive)?.content == localString) return true
            val localNumber = localValue.flexibleLong
            if (localNumber != null && remoteValue.flexibleLong == localNumber) return true
        }
        return false
    }

    /** A remote score as the app's 1–10, or `null` for none (0 or absent). */
    fun score(value: JsonElement?): Int? = value.flexibleInt?.takeIf { it > 0 }?.coerceIn(1, 10)
}
