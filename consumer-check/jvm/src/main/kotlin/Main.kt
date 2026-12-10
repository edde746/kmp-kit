package consumer.jvm

import com.edde746.desktop.DisplayAwake
import com.edde746.focus.FocusMemory
import com.edde746.trackers.TrackerService
import consumer.jvm.strings.T

fun main() {
    check(T.title == "Consumer") { T.title }
    check(T.items(1) == "1 item") { T.items(1) }
    check(T.items(2) == "2 items") { T.items(2) }
    check(T.locale == "en")
    // The libraries' classes load from the published jars.
    println("strings ok; ${TrackerService.entries.size} tracker services; ${DisplayAwake::class.simpleName}; ${FocusMemory::class.simpleName}")
}
