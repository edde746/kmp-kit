package dev.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * The hit target of a control drawn smaller than a finger's least target: a square of at least [side], centred on the
 * control, that takes its taps and is its bounds for screen readers, while the row lays out the drawn size alone.
 * [bounds] goes before the control's click handling and [square] after it.
 */
public class HitTarget internal constructor(private val side: Dp) {
    private var drawn = IntSize.Zero

    /** Lays out the drawn size in the row, centred on the square. */
    public val bounds: Modifier = Modifier.layout { measurable, constraints ->
        val square = measurable.measure(constraints)
        val size = drawn
        layout(size.width, size.height) { square.place((size.width - square.width) / 2, (size.height - square.height) / 2) }
    }

    /** The square, at least [side] each way, the drawn control centred in it. */
    public val square: Modifier = Modifier.layout { measurable, constraints ->
        val control = measurable.measure(constraints)
        drawn = IntSize(control.width, control.height)
        val least = side.roundToPx()
        val width = maxOf(control.width, least)
        val height = maxOf(control.height, least)
        layout(width, height) { control.place((width - control.width) / 2, (height - control.height) / 2) }
    }
}

/** One control's [HitTarget]; null unless touch is the window's input ([PrimaryInput.Touch]). */
@Composable
public fun rememberHitTarget(side: Dp = 48.dp): HitTarget? {
    if (primaryInput() != PrimaryInput.Touch) return null
    return remember(side) { HitTarget(side) }
}
