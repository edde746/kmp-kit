package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusRequesterModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.requestFocus
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.TraversableNode.Companion.TraverseDescendantsAction
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.node.traverseDescendants
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.semantics.clearAndSetSemantics

/**
 * The focus of an app and its overlays (dialogs, sheets, lines over the screens, pages over the whole app), placed once
 * around them ([FocusHostBox]). Focus an overlay held goes back, once it closes, to the control that had focus as it
 * opened ([opener]), or, when that control is gone, to the control nearest its place on its screen; never to the
 * navigation ([closed]). An overlay takes its [opener] as it opens, before anything in it takes focus, and tells
 * [closed] once it is gone.
 *
 * The host is the one place that knows which overlays are open, read from the app's own overlay state (both lambdas
 * read snapshot state, so the box follows them):
 * - [covered]: a modal overlay (a dialog, a sheet: one with a scrim that keeps touch and focus from what lies under it)
 *   is open over the content. The content then keeps no focus of its own to restore and a screen reader doesn't reach
 *   it ([FocusHostBox]).
 * - [overlayFocused]: an overlay that covers nothing (a line over the screens) has focus, or is taking it.
 *
 * While either holds, an overlay is still open: focus an overlay that closes gives back is offered to an opener in the
 * one still open, else that overlay takes it back itself. An overlay that closes without focus (`held` false, see
 * [closed]) while another stays open and no focus is on its way back from an earlier close offers none: its opener
 * isn't tried, and focus stays where the app or the platform has it.
 *
 * [RestoreFocus]'s two guarded requests (as its screen comes on view with its content ready, and as touch mode ends)
 * move focus from an overlay only where the overlay is drawn in a [FocusLayer] that is on top ([FocusLayer] says
 * which). Outside one (the content, an overlay drawn without one) they move focus only while no overlay is open, so in
 * a host that draws no [FocusLayer] they move none while an overlay is open, an overlay's own lists' included.
 */
public class FocusHost(
    private val covered: () -> Boolean,
    private val overlayFocused: () -> Boolean = { false },
) {
    /** A modal overlay covers the content ([covered]). */
    internal val isCovered: Boolean get() = covered()

    /** An overlay is still open over the content: one that covers it, or one with focus. */
    internal fun overlayOpen(): Boolean = covered() || overlayFocused()

    /** The [FocusLayer]s composed. */
    internal val layers = mutableListOf<OverlayLayer>()

    /**
     * Counts the times a layer came to own focus ([OverlayLayer.since]): a modal one opening, another taking focus. A
     * request in a [FocusLayer] ends once it changes ([RestoreFocus]), even when the layer that took focus has given it
     * back before the request's next frame.
     */
    internal var ownerships = 0L
        private set

    /** A layer owns focus from now on: it is the newest to. */
    internal fun owns(layer: OverlayLayer) {
        layer.since = ++ownerships
    }

    /** Focus is in the content: the [FocusHostBox]'s, given to the host it is drawn with. */
    internal var contentFocused = false

    /**
     * The [FocusLayer] whose [RestoreFocus] may move focus: of those that own focus (a modal one from the moment it
     * opened, another while it has focus), the one that came to own it last. None while one of the overlays drawn
     * outside a [FocusLayer] shows it does: it has focus, or it covers the content ([covered]) while no modal layer is
     * open.
     */
    internal fun topLayer(): OverlayLayer? {
        var top: OverlayLayer? = null
        var modal = false
        var focused = false
        for (layer in layers) {
            modal = modal || layer.modal
            focused = focused || layer.focused
            if ((layer.modal || layer.focused) && (top == null || layer.since > top.since)) top = layer
        }
        if (covered() && !modal) return null
        if (!focused && appFocus.live.held && !contentFocused && !holder.held) return null
        return top
    }

    /**
     * Whether a [RestoreFocus] in [layer] may move focus: it is the [topLayer]; outside a [FocusLayer] (null: the
     * content, an overlay drawn outside one), while no overlay is open.
     */
    internal fun onTop(layer: OverlayLayer?): Boolean = if (layer == null) !overlayOpen() else topLayer() === layer

    /**
     * The app under the overlays, focus's last way back to it ([home]). Its focus restorer finds only the child of the
     * app that had focus, one level deep: an element inside a group of its own (a scrolling column) isn't found again,
     * and focus goes to the app's first element, the navigation. The restorer is there only while no overlay covers the
     * content and the [holder] doesn't hold focus: it sends any focus coming into the app to the child it kept, and
     * focus passes through the app while an overlay is open (Android drops focus on the navigation, the window's first
     * element, as the focused control in a sheet leaves), or leaves it for the holder from the navigation, which it
     * would keep, sending focus there as it comes back to the screen on view. So an overlay that closes
     * with its opener gone and no screen on view able to take focus leaves focus on the app's first element, the
     * navigation, not on the part of the app the restorer had kept.
     */
    internal val contentFocus = FocusRequester()

    /** The [FocusMemory]s composed in the app ([rememberFocusMemory]): the screens' elements focus can go back to. */
    internal val memories = mutableListOf<FocusMemory>()

    /** The screens composed in the app ([ScreenFocus]): the one on view takes focus no opener gets back ([home]). */
    internal val screens = mutableListOf<ScreenFocus>()

    /** Whether anything in the app or its overlays has focus ([focusHome]). */
    internal val appFocus = AppFocus()

    /**
     * [surface] (any key of its own: a shelf, a list) starts handing focus on itself: its focused element left and it
     * moves focus to the element taking its place, which may take a few frames to compose. Meanwhile a [focusHome]
     * around it doesn't take the drop as its own (for about two seconds at most), and takes it after only if the
     * surface left focus nowhere. Call [endHandOff] once focus has moved, or the surface gave up, and as it leaves.
     */
    public fun startHandOff(surface: Any) {
        appFocus.handOffs += surface
    }

    /** [surface]'s hand-off ([startHandOff]) is over. */
    public fun endHandOff(surface: Any) {
        appFocus.handOffs -= surface
    }

    /** The control ([overlayOpener]) that has focus, while one has; focus arriving at one ends a pending [follow]. */
    internal var focusedControl: OpenerNode? = null
        set(value) {
            field = value
            if (value != null) leaving = null
        }

    /**
     * The control an overlay gave focus back to ([FocusOpener]) while it keeps it: gone with it (the action the overlay
     * confirmed replaced it after the overlay closed: Disconnect turning into Connect once a server answers), it hands
     * focus to the control taking its place ([left]).
     */
    internal var returned: OpenerNode? = null

    /** Holds focus between an overlay leaving and focus going back ([closed]). */
    internal val holder = FocusHolder()

    /** The opener of the overlay that closed last, until [settle] has given focus back. */
    private var closing: FocusOpener? = null

    /** Counts the overlays that closed: each has [settle] run a frame later. */
    internal var closings by mutableLongStateOf(0L)
        private set

    /** The place of the [returned] control that left with focus, until [follow] has moved focus on. */
    private var leaving: ControlPlace? = null

    /**
     * Where focus goes back to from an overlay opening now: the element that has focus, by its key where a screen's
     * [FocusMemory] knows it, and as the control it is ([overlayOpener]); null when focus is on neither (the
     * navigation, nothing).
     */
    public fun opener(): FocusOpener? {
        val memory = memories.firstOrNull { it.focusedKey != null }
        val control = focusedControl
        if (memory == null && control == null) return null
        return FocusOpener(memory, memory?.focusedKey, control, control?.currentPlace())
    }

    /**
     * An overlay opened from [opener] has closed; [held]: it had focus. Focus leaves it at once, while its focused
     * control is still there to leave (once that control is gone, the platform puts focus on the window's first
     * control, the navigation): to the opener if it can take it now, else to the [holder]. A frame later, once the
     * screens under it have changed with what closed it (a Connect enabled again as its dialog closes, or turned into
     * Disconnect as the service connects), [settle] gives focus back. While another overlay stays open, focus goes back
     * to the opener only while the [holder] has it, from this close ([held]) or an earlier one still on its way back:
     * closed with [held] false and none on its way back, the opener isn't tried, and focus stays where the app or the
     * platform has it.
     */
    public fun closed(opener: FocusOpener?, held: Boolean) {
        closing = opener
        if (held && opener?.exact(this) != true) holder.take()
        closings++
    }

    /**
     * [closed]'s second half. Focus that is in no screen (the [holder] kept it, or the overlay had let it go as it slid
     * away and nothing took it) goes to the opener, else (gone) to its screen's place for it or the control nearest its
     * place, else to the screen on view ([home]); focus something took meanwhile (the next screen) stays. While an
     * overlay is still open ([overlayOpen]) focus goes back to an opener in it, but only from the [holder]: one that
     * closed without focus (`held` false) while the holder hasn't it gets none, and focus stays where it is, wherever the
     * app or the platform put it. [contentFocused]: focus is in the content ([FocusHostBox]).
     */
    internal fun settle(contentFocused: Boolean) {
        val opener = closing
        closing = null
        if (overlayOpen()) {
            if (holder.held) opener?.exact(this)
            return
        }
        if (!contentFocused && opener?.restore(this) != true) home()
    }

    /** The [returned] control at [place] left with focus: the surface that takes the drop [follow]s it. */
    internal fun left(place: ControlPlace) {
        leaving = place
    }

    /**
     * Focus to the control nearest the place of the [returned] control that left with it, unless an overlay has opened
     * since; true if it moved. Asked first by the surface that takes the drop ([focusHome]), once what replaced the
     * control is laid out.
     */
    internal fun follow(): Boolean {
        val place = leaving ?: return false
        leaving = null
        if (overlayOpen()) return false
        returned = place.nearest() ?: return false
        return true
    }

    /** Focus to the screen on view (its remembered element, else its first), else through the app's restorer. */
    private fun home(): Boolean = screens.firstOrNull { it.onView() }?.home() == true || contentFocus.requestFocus()
}

/** The [FocusHost] of the [FocusHostBox] around this. */
public val LocalFocusHost: ProvidableCompositionLocal<FocusHost?> = compositionLocalOf { null }

/**
 * [content] and its [overlays] (drawn over it, in order) under [host]'s focus: placed once around the app. An overlay
 * that closes gives focus back to the control that opened it ([FocusHost.closed]). While the host says the content is
 * covered (a dialog or a sheet is open over it) the content keeps no focus of its own to restore
 * ([FocusHost.contentFocus]) and a screen reader doesn't reach it, as the overlay's scrim keeps touch and focus from it.
 * While the host holds focus on its way back ([FocusHost.closed]) the content also keeps no focus of its own to
 * restore (a screen reader still reaches it): focus that left the content for the holder from the navigation (a
 * column's Right giving it back to an element gone with its screen) would else be sent back to the navigation as the
 * host gives it to the screen on view.
 * [overlays] draws each open overlay, each in a [FocusLayer] of its own or none in one; where several are open, the app
 * keeps a screen reader on the newest (clearing the semantics of those under it), as only it knows their order.
 */
@Composable
public fun FocusHostBox(
    host: FocusHost,
    modifier: Modifier = Modifier,
    overlays: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    // Whether the content has focus, kept by the box: a host given in place of another is told nothing until focus
    // changes, and takes it from here, before any request starting in the overlays reads it.
    val contentFocused = remember { booleanArrayOf(false) }
    DisposableEffect(host) {
        host.contentFocused = contentFocused[0]
        onDispose { }
    }
    val covered = host.isCovered
    Box(modifier.then(host.appFocus.modifier)) {
        CompositionLocalProvider(LocalFocusHost provides host) {
            Box(
                Modifier
                    .fillMaxSize()
                    .then(if (covered) Modifier.clearAndSetSemantics { } else Modifier)
                    .onFocusChanged {
                        contentFocused[0] = it.hasFocus
                        host.contentFocused = it.hasFocus
                    }
                    .focusRequester(host.contentFocus)
                    .then(if (covered || host.holder.held) Modifier else Modifier.focusRestorer())
                    .focusGroup(),
            ) { content() }
            Box(host.holder.modifier)
            overlays()
        }
    }
    LaunchedEffect(host.closings) {
        if (host.closings == 0L) return@LaunchedEffect
        // After the overlay has left the layout, and the screens under it have changed with what closed it.
        withFrameNanos { }
        host.settle(contentFocused[0])
    }
}

/**
 * One overlay of the [FocusHostBox] as a layer of focus, for its lists' [RestoreFocus]: place it around each overlay
 * where the box's `overlays` draws it, every one or none. [modal]: a dialog or a sheet, which owns focus from the moment
 * it opens; else (a line over the screens) the overlay owns focus only while it has it, so a line that never takes
 * focus (a notice) never does.
 *
 * Of the layers that own focus, the one that came to own it last is on top. [RestoreFocus]'s two guarded requests (as
 * its screen comes on view with its content ready, and as touch mode ends) move focus from a layer only while it is on
 * top, and end once another layer comes to own focus, even for a moment: a sheet's own list takes focus as its rows
 * come, a notice showing over it too, while a list becoming ready under a dialog, another sheet or a line that has
 * focus leaves focus where it is. A request held back or ended that way doesn't wait for its layer to be on top again:
 * the overlay over it, as it closes with focus, offers focus back to where it was as it opened ([FocusHost.closed]),
 * which takes it only while it is there and can. One that closes without focus (`held` false) while no focus is on its
 * way back from an earlier close offers none: focus stays where the app or the platform has it.
 *
 * Outside a FocusLayer (the content, an overlay drawn without one) those requests move focus only while no overlay is
 * open: in a box that draws no overlay in one, no overlay's list takes focus that way while it is open. The box doesn't
 * know the order of overlays drawn in a FocusLayer and outside one; it keeps every layer's requests from moving focus
 * while one outside has focus, or covers the content with no modal layer open, but one that opens over a layer
 * without taking focus yet is under it.
 *
 * [modal] can change while the layer is shown: it keeps its focus, and comes to own focus once it does by the new mode
 * (turning modal without focus). A request starts in the layer and its host as they are then.
 *
 * [content] is drawn in a box of its size, which follows its focus.
 */
@Composable
public fun FocusLayer(modal: Boolean, content: @Composable () -> Unit) {
    val host = LocalFocusHost.current
    // One for as long as the layer is composed, whatever its mode: its focus and its place among the others stay. In
    // its host, by its mode, before the effects of its content start: a request starting as the layer opens finds it.
    val layer = remember { OverlayLayer() }
    DisposableEffect(layer) { onDispose { layer.bind(null, modal = false) } }
    DisposableEffect(host, modal) {
        layer.bind(host, modal)
        onDispose { }
    }
    Box(Modifier.onFocusChanged { layer.focusChanged(it.hasFocus) }, propagateMinConstraints = true) {
        CompositionLocalProvider(LocalFocusLayer provides layer, content = content)
    }
}

/**
 * A [FocusLayer]'s state: the [host] it is in, whether it is [modal], whether it has [focused] focus, and when it came
 * to own focus last ([since]). It owns focus while modal or focused, and comes to own it (stamped by its host) as it
 * starts to, or as it comes into a host owning it.
 */
internal class OverlayLayer {
    var host: FocusHost? = null
        private set
    var modal = false
        private set
    var focused = false
        private set
    var since = 0L

    private val owning: Boolean get() = modal || focused

    /** The layer is in [host] (null: gone), [modal] or not. */
    fun bind(host: FocusHost?, modal: Boolean) {
        val owned = owning && host === this.host
        if (host !== this.host) {
            this.host?.layers?.remove(this)
            host?.layers?.add(this)
            this.host = host
        }
        this.modal = modal
        if (owning && !owned) host?.owns(this)
    }

    /** Focus is in the layer ([hasFocus]) or not. */
    fun focusChanged(hasFocus: Boolean) {
        val owned = owning
        focused = hasFocus
        if (owning && !owned) host?.owns(this)
    }
}

/** The [FocusLayer] composed here; null outside one (the content, an overlay drawn outside one). */
internal val LocalFocusLayer: ProvidableCompositionLocal<OverlayLayer?> = staticCompositionLocalOf { null }

/**
 * Makes this control one an overlay gives focus back to: a dialog, sheet or line that opens while it has focus returns
 * focus to it once it closes, or, when it is gone by then (the action the overlay confirmed replaced it: a Connect
 * turned into Disconnect), to the control nearest its place on its screen ([FocusHost.closed]). Give it to every
 * control (buttons, rows, chips, icon buttons, cards, links). Place it before the control's focus target.
 */
public fun Modifier.overlayOpener(): Modifier = this then OverlayOpenerElement

/**
 * Whether the controls composed here are openers ([overlayOpener]). A navigation's aren't: it opens no overlay, and
 * focus that sat there as one opened (the platform puts focus on the window's first control, the navigation, when the
 * focused one leaves) goes to the screen on view as it closes, never back to the navigation. A control picks up a
 * change of it while attached.
 */
public val LocalOverlayOpeners: ProvidableCompositionLocal<Boolean> = compositionLocalOf { true }

private data object OverlayOpenerElement : ModifierNodeElement<OpenerNode>() {
    override fun create() = OpenerNode()

    override fun update(node: OpenerNode) = Unit
}

private object OpenerKey

/** [overlayOpener]'s node: tells the [FocusHost] while its control has focus, and gives it focus. */
internal class OpenerNode :
    Modifier.Node(),
    FocusEventModifierNode,
    FocusRequesterModifierNode,
    CompositionLocalConsumerModifierNode,
    ObserverModifierNode,
    TraversableNode {
    override val traverseKey: Any get() = OpenerKey

    private var host: FocusHost? = null
    private var focused = false

    /** The screen the control is on, null outside one (a player, an overlay). */
    var screen: ScreenFocus? = null
        private set

    /** The lazy list item the control is in ([LocalPinnableContainer], one per item): its row. */
    var item: PinnableContainer? = null
        private set

    /** Where the control was when it last had focus. */
    var place: ControlPlace? = null
        private set

    // The host, the openers flag and the lazy item, read where the control is attached and again as they change there.
    override fun onAttach() = onObservedReadsChanged()

    override fun onObservedReadsChanged() = observeReads {
        val opener = currentValueOf(LocalOverlayOpeners)
        host = if (opener) currentValueOf(LocalFocusHost) else null
        screen = if (opener) (findNearestAncestor(ScreenAnchorKey) as? ScreenAnchorNode)?.screen else null
        item = if (opener) currentValueOf(LocalPinnableContainer) else null
    }

    override fun onFocusEvent(focusState: FocusState) {
        // Told after it has left: [onDetach] has seen to it.
        if (!isAttached) return
        val host = host ?: return
        if (focusState.isFocused) {
            focused = true
            host.focusedControl = this
            place = currentPlace()
        } else if (focused) {
            focused = false
            if (host.focusedControl === this) host.focusedControl = null
            if (host.returned === this) {
                host.returned = null
                // Compose gives focus to the next element before telling the one losing it: nothing focused now is a
                // drop (it is leaving, or was disabled), and the control nearest its place gets focus; else focus moved
                // on (a key, a screen taking it), and stays where it went.
                if (!host.appFocus.held) place?.let(host::left)
            }
        }
    }

    override fun onDetach() {
        val host = host ?: return
        if (host.focusedControl === this) host.focusedControl = null
        if (host.returned === this) {
            host.returned = null
            // Gone with focus an overlay gave it back, before its focus target told it: the control nearest its place
            // gets it.
            if (focused) place?.let(host::left)
        }
        focused = false
        this.host = null
    }

    /** Where the control is now; null once it has left. */
    fun currentPlace(): ControlPlace? =
        if (isAttached) ControlPlace(screen, item, requireLayoutCoordinates().boundsInRoot()).also { place = it } else null

    /** Focus to the control; false once it has left, or while it is disabled. */
    fun takeFocus(): Boolean = isAttached && requestFocus()

    /** How far the control's centre is from [bounds]' (root pixels); null while it isn't on view. */
    fun distanceTo(bounds: Rect): Float? {
        if (!isAttached) return null
        val coordinates = requireLayoutCoordinates()
        if (coordinates.boundsInWindow().isEmpty) return null
        return (coordinates.boundsInRoot().center - bounds.center).getDistance()
    }
}

/** A control's place: its [screen], its lazy list [item] (its row) and its [bounds] in the root (pixels). */
internal class ControlPlace(val screen: ScreenFocus?, val item: PinnableContainer?, val bounds: Rect) {
    /**
     * Focus to the control nearest this place on its screen: one in the same row first, then by distance, never one off
     * view or outside the screen (the navigation). The row comes first because what changed the screen can also move
     * it: a notice arriving at the top of the list as a service connects pushes the row down by about a row.
     */
    fun nearest(): OpenerNode? {
        val anchor = screen?.anchor ?: return null
        val candidates = ArrayList<Pair<OpenerNode, Float>>()
        anchor.traverseDescendants(OpenerKey) { node ->
            if (node is OpenerNode && node.screen === screen) node.distanceTo(bounds)?.let { candidates += node to it }
            TraverseDescendantsAction.ContinueTraversal
        }
        candidates.sortWith(compareBy({ (node, _) -> item == null || node.item !== item }, { (_, distance) -> distance }))
        return candidates.firstOrNull { (node, _) -> node.takeFocus() }?.first
    }
}

/**
 * Where focus goes back to once an overlay closes ([FocusHost.opener]): the element that had focus as it opened, by
 * its [key] where a screen's [memory] knows it, and as the [control] it is ([overlayOpener]) with its [place].
 */
public class FocusOpener internal constructor(
    private val memory: FocusMemory?,
    private val key: String?,
    private val control: OpenerNode?,
    private val place: ControlPlace?,
) {
    /** Focus to the element itself; false while it can't take it (gone, or still disabled while the overlay was up). */
    internal fun exact(host: FocusHost): Boolean {
        if (memory != null && key != null) return memory.focus(key)
        if (control?.takeFocus() != true) return false
        host.returned = control
        return true
    }

    /**
     * Focus to the element, else, once it is gone, to the place its screen keeps for that ([FocusMemory]'s fallback: a
     * grid's first card), else to the control nearest its place ([ControlPlace.nearest]); false when none takes it.
     */
    internal fun restore(host: FocusHost): Boolean {
        if (exact(host)) return true
        if (memory?.fallback?.let(memory::place) == true) return true
        host.returned = place?.nearest() ?: return false
        return true
    }
}

/**
 * Holds focus between an overlay leaving and focus going back to its opener ([FocusHost.closed]): a focus target of
 * no size beside the app, which takes focus only while asked to, so the platform never moves it to the window's first
 * control (the navigation) meanwhile.
 */
internal class FocusHolder {
    private val requester = FocusRequester()
    private var armed = false

    /** Whether it has focus; read in composition ([FocusHostBox]). */
    var held by mutableStateOf(false)
        private set

    /** Its place, beside the app's content in the [FocusHostBox]. */
    val modifier: Modifier = Modifier
        .onFocusChanged { state ->
            held = state.isFocused
            if (!held) armed = false
        }
        .focusRequester(requester)
        .focusProperties { canFocus = armed }
        .focusTarget()

    /** Takes focus. */
    fun take() {
        armed = true
        if (!requester.requestFocus()) armed = false
    }
}
