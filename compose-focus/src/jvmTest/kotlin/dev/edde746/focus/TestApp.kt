package dev.edde746.focus

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp

/** A button as an app's controls are: an overlay opener ([overlayOpener]) that takes clicks and focus. */
@Composable
internal fun Button(label: String, onClick: () -> Unit = {}, modifier: Modifier = Modifier) {
    BasicText(label, modifier.overlayOpener().clickable(onClick = onClick).padding(8.dp))
}

/** An app ([FocusHostBox]) around [content], with a [TestDialog] of [dialogContent] over it while [dialog]. */
@Composable
internal fun TestApp(
    modifier: Modifier = Modifier,
    dialog: Boolean = false,
    dialogContent: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val open by rememberUpdatedState(dialog)
    val host = remember { FocusHost(covered = { open }) }
    FocusHostBox(host, modifier, overlays = { if (dialog) TestDialog(content = dialogContent) }, content = content)
}

/**
 * A dialog as an app draws one, in a [FocusLayer] of its own, [modal] unless said otherwise, unless [layer] is false (an
 * app that gives its overlays none): it takes its opener from the [FocusHost] as it opens, moves focus into itself,
 * keeps a dropped focus in it ([focusHomeGroup]) and tells the host when it has closed.
 */
@Composable
internal fun TestDialog(layer: Boolean = true, modal: Boolean = true, content: @Composable () -> Unit) {
    if (layer) FocusLayer(modal) { DialogCard(content) } else DialogCard(content)
}

@Composable
private fun DialogCard(content: @Composable () -> Unit) {
    val host = LocalFocusHost.current
    val opener = remember { host?.opener() }
    val held = remember { booleanArrayOf(false) }
    val card = remember { FocusRequester() }
    Column(Modifier.onFocusChanged { held[0] = it.hasFocus }.focusHomeGroup { card.requestFocus() }.focusRequester(card).focusGroup()) {
        content()
    }
    LaunchedEffect(Unit) { card.requestFocus() }
    DisposableEffect(host) { onDispose { host?.closed(opener, held[0]) } }
}
