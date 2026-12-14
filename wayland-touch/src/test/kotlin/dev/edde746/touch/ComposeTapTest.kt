@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package dev.edde746.touch

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A touch screen's taps, as the router sends them, in a Compose scene whose mouse hovers by Compose's own input. */
class ComposeTapTest {
    private val router = TouchRouter(resolve = { "main" }, surfaceOf = { 0x100L }, place = { _, x, y -> x.toFloat() to y.toFloat() })
    private var scene: ImageComposeScene? = null
    private var time = 0L

    @AfterTest
    fun close() {
        scene?.close()
    }

    private fun scene(content: @Composable () -> Unit) =
        ImageComposeScene(400, 400, content = content).also { scene = it; it.render(time) }

    /**
     * The mouse comes to rest at ([x], [y]), as the panel's mouse events bring it: Compose sends it again where it is
     * as the content under it changes.
     */
    private fun ImageComposeScene.hover(x: Float, y: Float) {
        assertEquals(null, router.mouse("main", x, y, buttons = 0))
        repeat(2) {
            time += 16
            sendPointerEvent(PointerEventType.Move, Offset(x, y), timeMillis = time)
            render(time)
        }
    }

    private fun ImageComposeScene.tap(x: Double, y: Double) {
        time += 16
        deliver(router.frame(listOf(TouchChange(1, TouchAction.Down, 0x100, x, y, time))))
        time += 60
        deliver(router.frame(listOf(TouchChange(1, TouchAction.Up, 0x100, x, y, time))))
        time += 400
        render(time)
    }

    private fun ImageComposeScene.deliver(routed: List<Routed<String>>) {
        for (send in routed.filterIsInstance<Routed.Send<String>>()) {
            sendPointerEvent(
                send.type.eventType, send.pointers.map { it.scenePointer() }, PointerButtons(), PointerKeyboardModifiers(),
                Offset.Zero, send.timeMillis, null, null,
            )
            render(send.timeMillis)
        }
    }

    @Test
    fun aTapUnderTheRestingMouseClicks() {
        var clicks = 0
        scene { Box(Modifier.size(200.dp).clickable { clicks++ }) }.apply {
            hover(50f, 50f)
            tap(50.0, 50.0)
        }
        assertEquals(1, clicks)
    }

    @Test
    fun aTapInAPopupWithTheMouseOutsideItReachesThePopup() {
        var main = 0
        var popup = 0
        scene {
            Box(Modifier.fillMaxSize().clickable { main++ })
            Popup(offset = IntOffset(200, 200)) { Box(Modifier.size(100.dp).clickable { popup++ }) }
        }.apply {
            hover(20f, 20f)
            tap(250.0, 250.0)
        }
        assertEquals(1 to 0, popup to main)
    }
}
