package dev.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

/** How the window is used first: the helpers that differ by device follow it. Later versions may add inputs. */
public enum class PrimaryInput {
    /** A touch screen (a phone, a tablet). */
    Touch,

    /** A D-pad remote (a TV, a desktop app in a 10-foot layout). */
    Remote,

    /** A keyboard and a mouse (a desktop window). */
    Pointer,
}

/** The window's [PrimaryInput], where the app decides it; null, the default: the platform's. */
public val LocalPrimaryInput: ProvidableCompositionLocal<PrimaryInput?> = staticCompositionLocalOf { null }

/**
 * [LocalPrimaryInput], else the platform's: on Android Remote on a television and Touch elsewhere, on the desktop
 * Pointer.
 */
@Composable
public fun primaryInput(): PrimaryInput = LocalPrimaryInput.current ?: platformPrimaryInput()

@Composable
internal expect fun platformPrimaryInput(): PrimaryInput
