package consumer.kmp

import com.edde746.trackers.TrackerService
import consumer.kmp.strings.T

/** The tracker services' count, as a plural of the strings: trackers' klibs and the generated code link together. */
fun services(): String = T.files(TrackerService.entries.size)
