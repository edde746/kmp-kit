package com.edde746.focus

import androidx.compose.runtime.staticCompositionLocalOf

/** How the window at hand is used first ([LocalPrimaryInput]): the helpers that differ by device follow it. */
enum class PrimaryInput {
    /** A touch screen (a phone, a tablet): a control drawn small takes taps in a larger square ([rememberHitTarget]). */
    Touch,

    /**
     * A D-pad remote (a TV): a text field waits for Select before it takes the remote's keys ([rememberKeyboardOnSelect])
     * and the remote can always leave it ([remoteLeavesField]).
     */
    Remote,

    /** A keyboard and a mouse (a desktop window). */
    Pointer,
}

/** The window's [PrimaryInput]: the app provides it. */
val LocalPrimaryInput = staticCompositionLocalOf { PrimaryInput.Pointer }
