package dev.edde746.focus

import android.content.res.Configuration
import android.view.InputDevice
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.LocalConfiguration

internal actual val desktopApp: Boolean = false

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal actual fun keyboardShows(): Boolean = WindowInsets.isImeVisible

// A full (alphabetic) keyboard is a keyboard; a remote, a D-pad, a game controller and the system's injected keys are not.
internal actual fun KeyEvent.fromKeyboard(): Boolean {
    val device = nativeKeyEvent.device ?: return false
    return device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC && !device.isVirtual &&
        nativeKeyEvent.isFromSource(InputDevice.SOURCE_KEYBOARD) && !nativeKeyEvent.isFromSource(InputDevice.SOURCE_DPAD)
}

internal actual fun KeyEvent.isContextMenuKey(): Boolean = key == Key.Menu || key == Key.ButtonX || key == Key.ButtonY

// Only the desktop hides its cursor (trackFocusVisibility's hidesCursor).
internal actual fun hiddenPointerIcon(): PointerIcon = PointerIcon.Default

@Composable
internal actual fun platformPrimaryInput(): PrimaryInput {
    val uiMode = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK
    return if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) PrimaryInput.Remote else PrimaryInput.Touch
}
