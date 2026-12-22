package dev.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key

internal actual val desktopPlatform: Boolean = true

@Composable
internal actual fun keyboardShows(): Boolean = false

// The desktop's keys come from its keyboard; a game controller the app reads itself reports its own input
// (FocusVisibility.reportNonPointerInput).
internal actual fun KeyEvent.fromKeyboard(): Boolean = true

internal actual fun KeyEvent.isContextMenuKey(): Boolean = key == Key.Menu

@Composable
internal actual fun platformPrimaryInput(): PrimaryInput = PrimaryInput.Pointer
