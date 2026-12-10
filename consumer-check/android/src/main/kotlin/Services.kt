package consumer.android

import com.edde746.focus.FocusMemory
import com.edde746.trackers.TrackerService
import consumer.android.strings.T

/** The libraries' classes and the generated strings in one Android app. */
fun services(): String = T.items(TrackerService.entries.size) + FocusMemory::class.simpleName
