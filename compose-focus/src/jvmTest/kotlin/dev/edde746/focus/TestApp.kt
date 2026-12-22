package dev.edde746.focus

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A button as an app's controls are: an overlay opener ([overlayOpener]) that takes clicks and focus. */
@Composable
internal fun Button(label: String, onClick: () -> Unit = {}, modifier: Modifier = Modifier) {
    BasicText(label, modifier.overlayOpener().clickable(onClick = onClick).padding(8.dp))
}

/**
 * An app ([FocusHostBox]) around [content], with a [TestDialog] of [dialogContent] over it while [dialog]; with
 * [android], what the library does by platform is what it does there.
 */
@Composable
internal fun TestApp(
    modifier: Modifier = Modifier,
    dialog: Boolean = false,
    dialogContent: @Composable () -> Unit = {},
    android: Boolean = false,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalDesktopApp provides !android) {
        FocusHostBox(modifier, overlays = { if (dialog) TestDialog(content = dialogContent) }, content = content)
    }
}

/** A dialog as an app draws one, or, not [modal], a line. */
@Composable
internal fun TestDialog(modal: Boolean = true, content: @Composable () -> Unit) {
    FocusLayer(modal) { Column { content() } }
}
