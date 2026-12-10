package com.edde746.trackers

/** The tracker services this library talks to. [id] is a stable form to store: never renamed. */
enum class TrackerService(val id: String) {
    TRAKT("trakt"),
    SIMKL("simkl"),
    MDBLIST("mdblist"),
    MYANIMELIST("mal"),
    ANILIST("anilist"),
    ;

    companion object {
        /** `null` for an id this version doesn't know (one a newer version stored). */
        fun fromId(id: String): TrackerService? = entries.firstOrNull { it.id == id }
    }
}
