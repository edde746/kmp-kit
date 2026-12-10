package com.edde746.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * The hit target of a control drawn smaller than a finger's least target (an icon button, a one-line button): on a
 * touch screen a square of at least [side] (Material's minimum interactive size, 48 dp), centred on the control. Its
 * [bounds] go before the control's click handling and its [square] after it: the square takes the taps and is the
 * control's bounds for screen readers, the control keeps its drawn size and place, and the row around it lays out the
 * drawn size alone, the square reaching over the room beside it. A remote moves focus and a pointer is precise: there,
 * as for a control drawn at least that large, nothing changes ([rememberHitTarget]).
 */
public class HitTarget internal constructor(private val side: Dp) {
    /** The drawn control's size, measured inside [square] for [bounds]. */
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

/** This window's [HitTarget] for one control, [side] at least: null unless touch is its input ([PrimaryInput.Touch]). */
@Composable
public fun rememberHitTarget(side: Dp = 48.dp): HitTarget? {
    if (primaryInput() != PrimaryInput.Touch) return null
    return remember(side) { HitTarget(side) }
}
