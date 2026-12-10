package consumer.kmp

import dev.edde746.trackers.TrackerService
import com.example.strings.T

/** A tracker service's id, beside a plural of the strings: trackers' klibs and the generated code link together. */
public fun services(): String = TrackerService.TRAKT.id + T.files(2)
