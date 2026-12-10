package com.edde746.trackers

/**
 * A tracker service this library talks to. [id] is a stable form to store: never renamed.
 *
 * A later version may add services: [entries] grows, and a `when` over services needs an `else` branch.
 */
public class TrackerService private constructor(public val id: String) {
    override fun toString(): String = id

    public companion object {
        public val TRAKT: TrackerService = TrackerService("trakt")
        public val SIMKL: TrackerService = TrackerService("simkl")
        public val MDBLIST: TrackerService = TrackerService("mdblist")
        public val MYANIMELIST: TrackerService = TrackerService("mal")
        public val ANILIST: TrackerService = TrackerService("anilist")

        /** Every service this version knows, in a fixed order. */
        public val entries: List<TrackerService> = listOf(TRAKT, SIMKL, MDBLIST, MYANIMELIST, ANILIST)

        /** `null` for an id this version doesn't know (one a newer version stored). */
        public fun fromId(id: String): TrackerService? = entries.firstOrNull { it.id == id }
    }
}
