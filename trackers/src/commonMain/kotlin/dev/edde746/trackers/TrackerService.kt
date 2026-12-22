package dev.edde746.trackers

/** A tracker service this library talks to. [id] is a stable form to store: never renamed. */
public enum class TrackerService(public val id: String) {
    TRAKT("trakt"),
    SIMKL("simkl"),
    MDBLIST("mdblist"),
    MYANIMELIST("mal"),
    ANILIST("anilist");

    override fun toString(): String = id

    public companion object {
        /** `null` for an id this version doesn't know (one a newer version stored). */
        public fun fromId(id: String): TrackerService? = entries.firstOrNull { it.id == id }
    }
}
