package dev.edde746.focus

import android.content.res.Configuration
import android.view.InputDevice
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration

internal actual val desktopPlatform: Boolean = false

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal actual fun keyboardShows(): Boolean = WindowInsets.isImeVisible

// A full (alphabetic) keyboard is a keyboard; a remote, a D-pad, a game controller and the system's injected keys are not.
internal actual fun KeyEvent.fromKeyboard(): Boolean {
    val device = nativeKeyEvent.device ?: return false
    return device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC && !device.isVirtual &&
        nativeKeyEvent.isFromSource(InputDevice.SOURCE_KEYBOARD) && !nativeKeyEvent.isFromSource(InputDevice.SOURCE_DPAD)
}

// A dead key, whose code point is negative, types nothing.
internal actual fun KeyEvent.typedText(): String? {
    if (!isTypingPress()) return null
    val codePoint = nativeKeyEvent.unicodeChar
    return if (codePoint > 0 && !Character.isISOControl(codePoint)) String(Character.toChars(codePoint)) else null
}

internal actual fun KeyEvent.isTypedBackspace(): Boolean = key == Key.Backspace && isTypingPress()

// Not [fromKeyboard]: a keyboard with a media menu key (many with a touchpad) counts as a D-pad too.
private fun KeyEvent.isTypingPress(): Boolean {
    val device = nativeKeyEvent.device ?: return false
    return type == KeyEventType.KeyDown && !device.isVirtual && device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
        !nativeKeyEvent.isCtrlPressed && !nativeKeyEvent.isMetaPressed
}

internal actual fun KeyEvent.isContextMenuKey(): Boolean = key == Key.Menu || key == Key.ButtonX || key == Key.ButtonY

@Composable
internal actual fun platformPrimaryInput(): PrimaryInput {
    val uiMode = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK
    return if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) PrimaryInput.Remote else PrimaryInput.Touch
}
