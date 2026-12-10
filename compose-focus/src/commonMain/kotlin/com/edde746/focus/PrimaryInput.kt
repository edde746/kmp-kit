package com.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * How the window at hand is used first ([LocalPrimaryInput]): the helpers that differ by device follow it. Later versions
 * may add inputs: a `when` over it keeps an `else` branch.
 */
public enum class PrimaryInput {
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

/**
 * The window's [PrimaryInput], where the app decides it (from its own form factor, or a setting: a desktop app in a
 * 10-foot layout provides [PrimaryInput.Remote]). Null, the default: the platform's ([primaryInput]).
 */
public val LocalPrimaryInput: ProvidableCompositionLocal<PrimaryInput?> = staticCompositionLocalOf { null }

/**
 * The window's [PrimaryInput]: [LocalPrimaryInput] where the app provides it, else the platform's: on Android
 * [PrimaryInput.Remote] on a television (its UI mode) and [PrimaryInput.Touch] elsewhere, on the desktop
 * [PrimaryInput.Pointer].
 */
@Composable
public fun primaryInput(): PrimaryInput = LocalPrimaryInput.current ?: platformPrimaryInput()

/** The platform's [PrimaryInput] ([primaryInput]). */
@Composable
internal expect fun platformPrimaryInput(): PrimaryInput
