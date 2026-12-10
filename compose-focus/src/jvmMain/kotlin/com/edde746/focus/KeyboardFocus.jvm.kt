package com.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerIcon
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

internal actual val desktopApp: Boolean = true

@Composable
internal actual fun keyboardShows(): Boolean = false

// The desktop's keys come from its keyboard; a game controller the app reads itself reports its own input
// (FocusVisibility.reportNonPointerInput).
internal actual fun KeyEvent.fromKeyboard(): Boolean = true

internal actual fun KeyEvent.isContextMenuKey(): Boolean = key.nativeKeyCode == java.awt.event.KeyEvent.VK_CONTEXT_MENU

// A headless JVM (a test run) has no cursor to hide, and AWT refuses to make one there.
private val hiddenCursor: PointerIcon by lazy {
    if (GraphicsEnvironment.isHeadless()) return@lazy PointerIcon.Default
    PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "hidden"))
}

internal actual fun hiddenPointerIcon(): PointerIcon = hiddenCursor

@Composable
internal actual fun platformPrimaryInput(): PrimaryInput = PrimaryInput.Pointer
