package dev.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint

internal actual val desktopPlatform: Boolean = true

@Composable
internal actual fun keyboardShows(): Boolean = false

// The desktop's keys come from its keyboard; a game controller the app reads itself reports its own input
// (FocusVisibility.reportNonPointerInput).
internal actual fun KeyEvent.fromKeyboard(): Boolean = true

// A window's typed characters come as events of their own beside the key's, of no type (AWT's KEY_TYPED, WM_CHAR).
internal actual fun KeyEvent.typedText(): String? {
    val codePoint = utf16CodePoint
    if (type != KeyEventType.Unknown || !Character.isValidCodePoint(codePoint) || Character.isISOControl(codePoint)) return null
    return if (codePoint == 0xFFFF) null else String(Character.toChars(codePoint)) // 0xFFFF: AWT's CHAR_UNDEFINED.
}

internal actual fun KeyEvent.isTypedBackspace(): Boolean =
    key == Key.Backspace && type == KeyEventType.KeyDown && !isCtrlPressed && !isMetaPressed

internal actual fun KeyEvent.isContextMenuKey(): Boolean = key == Key.Menu

@Composable
internal actual fun platformPrimaryInput(): PrimaryInput = PrimaryInput.Pointer
