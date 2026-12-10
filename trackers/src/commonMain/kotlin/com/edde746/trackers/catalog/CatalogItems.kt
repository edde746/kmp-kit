package com.edde746.trackers.catalog

/** Helpers for reading the services' list items into [CatalogItem]s. */
internal object CatalogItems {
    /** `2010`, or null for a missing or nonsensical year. */
    fun year(value: Long?): Int? = value?.takeIf { it in 1800..9999 }?.toInt()

    /** The protocol-less image URLs some services send (`walter-r2.trakt.tv/…`) made absolute. */
    fun absoluteUrl(url: String?): String? = when {
        url.isNullOrBlank() -> null
        url.startsWith("https://") || url.startsWith("http://") -> url
        url.startsWith("//") -> "https:$url"
        else -> "https://$url"
    }

    /** A positive id as the ids' `Int`, or null. */
    fun id(value: Long?): Int? = value?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
}
