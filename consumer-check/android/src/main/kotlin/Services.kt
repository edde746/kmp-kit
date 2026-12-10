package consumer.android

import dev.edde746.focus.FocusMemory
import dev.edde746.trackers.TrackerService
import consumer.android.strings.T

/** The libraries' classes and the generated strings in one Android app. */
fun services(): String = T.items(2) + TrackerService.TRAKT.id + FocusMemory::class.simpleName
