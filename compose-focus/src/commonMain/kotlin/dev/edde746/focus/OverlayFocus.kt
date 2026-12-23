package dev.edde746.focus

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusRequesterModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.node.traverseDescendants
import androidx.compose.ui.semantics.clearAndSetSemantics

/** The focus of an app and its overlays, one per [FocusHostBox] ([LocalFocusHost]). */
public class FocusHost internal constructor() {
    internal val appFocus = AppFocus()

    internal val holder = FocusHolder(appFocus)

    internal val memories = mutableListOf<FocusMemory>()
    internal val screens = mutableListOf<ScreenFocus>()

    internal val contentFocus = FocusRequester()

    /** The open layers, the one that came to own focus last at the end. */
    private val layers = mutableStateListOf<FocusLayerState>()

    /** Counts the times a layer came to own focus. */
    internal var ownerships = 0
        private set

    /** An overlay owns focus: a modal [FocusLayer] is open, or another has focus. */
    public val isOverlayOpen: Boolean get() = topLayer() != null

    /** A modal layer is open over the content (not one drawn in it). */
    internal val isCovered: Boolean get() = layers.any { it.modal && !it.inContent }

    internal fun topLayer(): FocusLayerState? = layers.lastOrNull { it.modal || it.hasFocus }

    internal fun covers(layer: FocusLayerState): Boolean = layers.indexOfLast { it.modal } > layers.indexOf(layer)

    internal fun opened(layer: FocusLayerState) {
        layers += layer
    }

    internal fun owns(layer: FocusLayerState) {
        layers -= layer
        layers += layer
        ownerships++
    }

    internal fun closed(layer: FocusLayerState) {
        layers -= layer
        val held = layer.hasFocus || layer.dropped
        // A notice that never took focus gives none back, nor does the whole app leaving.
        if ((held || layer.modal) && appFocus.attached) giveBack(layer.opener, leave = held)
    }

    private var returning: FocusPlace? = null

    /** Counts the times focus was given back, each followed by [settle]. */
    internal var returns by mutableIntStateOf(0)
        private set

    /** Focus is moving back: a line it enters keeps its opener. */
    internal var givingBack = false
        private set

    /**
     * Gives focus back to [place]. With [leave] it leaves where it is at once, before its control goes and the platform
     * hands it to the window's first: to [place], or to the [holder] until [settle].
     */
    internal fun giveBack(place: FocusPlace?, leave: Boolean) {
        returning = place
        if (leave && !returnTo(place, near = false)) holder.take()
        returns++
    }

    /** Once the screens have changed with what closed the overlay, where nothing took focus meanwhile. */
    internal fun settle() {
        val place = returning
        returning = null
        val taken = (appFocus.held && !holder.held) || layers.any { it.hasFocus }
        if (!taken) giveBackNow(place)
    }

    /**
     * To [place], else to the layer still open, else to the screen on view; false when none takes focus. In touch mode
     * no element takes focus it didn't have: the layer or the screen holds focus itself.
     */
    internal fun giveBackNow(place: FocusPlace?): Boolean {
        val touch = appFocus.touch
        if (returnTo(place, near = !touch)) return true
        val under = layers.lastOrNull { it.modal }?.node
        if (under != null) return (!touch && under.home()) || under.hold()
        val screen = screens.firstOrNull { it.onView() }
        if (touch) return screen?.hold() == true
        return screen?.home() == true || contentFocus.requestFocus()
    }

    /**
     * Focus to [place]'s element, or where [near] to the one nearest it. To none on a touch screen: only a text field
     * takes focus by touch, and it would raise the keyboard, also where the user had put that away.
     */
    private fun returnTo(place: FocusPlace?, near: Boolean): Boolean {
        if (place == null || appFocus.touchScreen) return false
        givingBack = true
        try {
            return if (near) place.restore() else place.exact()
        } finally {
            givingBack = false
        }
    }

    /**
     * [surface] (any key of its own: a shelf) starts handing focus on: its focused element left, and the one taking its
     * place may take a few frames to compose. A [focusHome] around it waits meanwhile, for about two seconds at most.
     * Call [endHandOff] once focus has moved or the surface gave up, and as it leaves.
     */
    public fun startHandOff(surface: Any) {
        appFocus.handOffs += surface
    }

    /** [surface]'s hand-off ([startHandOff]) is over. */
    public fun endHandOff(surface: Any) {
        appFocus.handOffs -= surface
    }

    internal var focusedControl: OpenerNode? = null
        set(value) {
            field = value
            if (value != null) left = null
        }

    /**
     * The control focus was given back to, while it keeps it: once the action the overlay confirmed replaces it, focus
     * goes to the control taking its place ([follow]).
     */
    internal var returned: OpenerNode? = null

    /** The place of the [returned] control that left with focus. */
    internal var left: ControlPlace? = null

    internal fun follow(): Boolean {
        val place = left ?: return false
        left = null
        if (isOverlayOpen) return false
        returned = place.nearest() ?: return false
        return true
    }

    /**
     * Where focus is now, to give it back later: for a move that isn't an overlay's (a TV's navigation column giving
     * Right back to the card it was entered from). Null when focus is on no element of a [FocusMemory] and no
     * [overlayOpener].
     */
    public fun focusedPlace(): FocusPlace? {
        val memory = memories.firstOrNull { it.focusedKey != null }
        val control = focusedControl
        if (memory == null && control == null) return null
        return FocusPlace(this, layers.lastOrNull { it.hasFocus }, memory, memory?.focusedKey, control)
    }
}

/** The [FocusHost] of the [FocusHostBox] around this. */
public val LocalFocusHost: ProvidableCompositionLocal<FocusHost?> = compositionLocalOf { null }

/**
 * An app's [content] with its [overlays] drawn over it, placed once around the app. Each overlay is a [FocusLayer].
 * While a modal one is open the content takes no focus and a screen reader doesn't reach it.
 */
@Composable
public fun FocusHostBox(modifier: Modifier = Modifier, overlays: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    val host = remember { FocusHost() }
    val covered = host.isCovered
    Box(modifier.then(host.appFocus.modifier)) {
        CompositionLocalProvider(LocalFocusHost provides host) {
            Box(
                Modifier
                    .fillMaxSize()
                    .then(if (covered) Modifier.clearAndSetSemantics { } else Modifier)
                    .then(ContentElement)
                    .focusGate { !host.isCovered }
                    .focusRequester(host.contentFocus)
                    // Not while focus passes through on its way back, which it would send to the part that had it last.
                    .then(if (covered || host.holder.held) Modifier else Modifier.focusRestorer())
                    .focusGroup(),
            ) { content() }
            Box(host.holder.modifier)
            overlays()
        }
    }
    LaunchedEffect(host.returns) {
        if (host.returns == 0) return@LaunchedEffect
        withFrameNanos { }
        host.settle()
    }
}

private data object ContentElement : ModifierNodeElement<ContentNode>() {
    override fun create() = ContentNode()

    override fun update(node: ContentNode) = Unit
}

/** Marks the content of a [FocusHostBox] for the layers drawn in it. */
private class ContentNode : Modifier.Node(), TraversableNode {
    override val traverseKey: Any get() = ContentKey
}

internal object ContentKey

/** An overlay's focus ([rememberFocusLayerState], [FocusLayer]). */
@Stable
public class FocusLayerState internal constructor() {
    /** Focus is in the overlay. */
    public var hasFocus: Boolean by mutableStateOf(false)
        private set

    internal var isOpen by mutableStateOf(false)
        private set

    internal var modal by mutableStateOf(false)
        private set

    /** Counts the times the layer began to keep focus. */
    internal var entries by mutableIntStateOf(0)
        private set

    /** Drawn in the [FocusHostBox]'s content, which it then doesn't cover as a whole. */
    internal var inContent by mutableStateOf(false)

    internal var opener: FocusPlace? = null
        private set

    /** Focus dropped from the layer a moment ago. */
    internal var dropped = false
        private set

    internal var initialFocus: FocusRequester? = null
    internal var node: FocusHomeNode? = null
    private val controls = FocusRequester()
    private var host: FocusHost? = null

    private val owning: Boolean get() = isOpen && (modal || hasFocus)

    /** The layer keeps focus: it takes it itself while none of its controls can. */
    internal val holds: Boolean get() = isOpen && modal

    /** A modal layer opened after this one covers it. */
    internal val isCovered: Boolean get() = holds && host?.covers(this) == true

    private inline fun change(block: () -> Unit) {
        val owned = owning
        val held = holds
        block()
        if (owning && !owned) host?.owns(this)
        if (holds && !held) entries++
    }

    internal fun open(host: FocusHost?, opener: FocusPlace?) {
        this.host = host
        this.opener = opener
        host?.opened(this)
        change { isOpen = true }
    }

    internal fun close() {
        if (!isOpen) return
        isOpen = false
        host?.closed(this)
    }

    internal fun changeMode(modal: Boolean) = change { this.modal = modal }

    internal fun focusChanged(hasFocus: Boolean, dropped: Boolean) {
        this.dropped = dropped
        change { this.hasFocus = hasFocus }
    }

    /** After the first frame, so focus a list in the layer took as it opened stays. */
    internal suspend fun enter() {
        if (!holds) return
        withFrameNanos { }
        if (!hasFocus && isOnTop()) node?.enter()
    }

    private fun isOnTop() = isOpen && host.let { it == null || it.topLayer() === this }

    private fun home(): Boolean {
        dropped = false
        if (!holds) return host?.giveBackNow(opener) == true
        // Nothing could take focus yet: ask for [initialFocus] only once something can.
        if (node?.holding == true) return controls.requestFocus().also { if (it) initialFocus?.requestFocus() }
        return initialFocus?.requestFocus() == true || controls.requestFocus()
    }

    internal val modifier: Modifier = Modifier
        .focusProperties {
            onEnter = {
                val from = host?.takeIf { !it.givingBack }
                when {
                    !isOpen || isCovered -> cancelFocusChange()
                    // A line takes focus when it likes: its opener is where focus was then.
                    !modal -> from?.focusedPlace()?.let { opener = it }
                }
            }
            // Focus asked for (Enter) may leave for an overlay over this one; what the layer covers doesn't let it in.
            onExit = { if (modal && isOnTop() && requestedFocusDirection != FocusDirection.Enter) cancelFocusChange() }
        }
        .then(FocusHomeElement(::home, group = true, layer = this))
        .focusRequester(controls)
        .focusGroup()
}

/**
 * The state of an overlay's [FocusLayer], remembered where the overlay is asked for: as it opens, the element that has
 * focus is its opener. Focus goes back there once [open] turns false or this leaves composition: at once, so an overlay
 * that slides away stays drawn without focus. Once the opener is gone focus goes to the control nearest its place on
 * its screen, else to the screen's fallback ([RestoreFocus]), else to the overlay still open, else to the screen on
 * view.
 *
 * A [modal] layer (a dialog, a sheet) owns focus while it is open: it takes focus as it opens, to [initialFocus] or its
 * first control, keeps the keys' moves inside, and takes focus back when its focused control leaves or the overlay over
 * it closes. What lies under it, the content and earlier modal layers, takes no focus and is hidden from screen
 * readers.
 *
 * Any other (a line over the screens, a menu in a popup of its own) neither takes nor keeps focus: move focus into it
 * yourself. Its opener is the element focus came from last.
 */
@Composable
public fun rememberFocusLayerState(modal: Boolean, open: Boolean = true, initialFocus: FocusRequester? = null): FocusLayerState {
    val host = LocalFocusHost.current
    val state = remember { FocusLayerState() }
    // Now, not in the effect: what opened the overlay may disable its opener in the same composition.
    val opener = remember(open) { if (open) host?.focusedPlace() else null }
    DisposableEffect(modal, initialFocus) {
        state.initialFocus = initialFocus
        state.changeMode(modal)
        onDispose { }
    }
    DisposableEffect(host, open) {
        if (open) state.open(host, opener)
        onDispose { state.close() }
    }
    return state
}

/**
 * Draws an overlay's [content] as the focus layer of [state]: in the [FocusHostBox]'s `overlays`, in a popup, or over
 * the content in the content itself. [modifier]'s key handling gets the overlay's keys also while the layer holds focus
 * itself (its list still loading).
 */
@Composable
public fun FocusLayer(state: FocusLayerState, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.then(if (state.isCovered) Modifier.clearAndSetSemantics { } else Modifier).then(state.modifier),
        propagateMinConstraints = true,
    ) {
        CompositionLocalProvider(LocalFocusLayer provides state, content = content)
    }
    LaunchedEffect(state, state.entries) { state.enter() }
}

/** [FocusLayer] with a state of its own ([rememberFocusLayerState]), for an overlay asked for where it is drawn. */
@Composable
public fun FocusLayer(
    modal: Boolean,
    modifier: Modifier = Modifier,
    open: Boolean = true,
    initialFocus: FocusRequester? = null,
    content: @Composable () -> Unit,
) {
    FocusLayer(rememberFocusLayerState(modal, open, initialFocus), modifier, content)
}

/** The [FocusLayer] composed here; null in the content. */
internal val LocalFocusLayer: ProvidableCompositionLocal<FocusLayerState?> = staticCompositionLocalOf { null }

/** Makes this control one an overlay gives focus back to. Give it to every control, before its focus target. */
public fun Modifier.overlayOpener(): Modifier = this then OverlayOpenerElement

/** Whether the controls composed here are openers ([overlayOpener]): false for a navigation's, which open no overlay. */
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

    /** Null where controls aren't openers. */
    private var host: FocusHost? = null
    private var focused = false
    private var anchor: ScreenAnchorNode? = null

    val screen: ScreenFocus? get() = anchor?.screen
    val layer: FocusLayerState? get() = currentValueOf(LocalFocusLayer)
    val isOpener: Boolean get() = host != null

    /** The lazy list item the control is in: its row. */
    private var item: PinnableContainer? = null

    private var place: ControlPlace? = null

    /** A lazy list gives a control's node to another item: another attachment. */
    var attachment = 0
        private set

    override fun onAttach() {
        attachment++
        anchor = findNearestAncestor(ScreenAnchorKey) as? ScreenAnchorNode
        onObservedReadsChanged()
    }

    override fun onObservedReadsChanged() = observeReads {
        item = currentValueOf(LocalPinnableContainer)
        val now = if (currentValueOf(LocalOverlayOpeners)) currentValueOf(LocalFocusHost) else null
        if (now !== host) {
            letGo()
            host = now
            if (focused) now?.focusedControl = this
        }
    }

    private fun letGo() {
        val host = host ?: return
        if (host.focusedControl === this) host.focusedControl = null
        if (host.returned === this) host.returned = null
    }

    override fun onFocusEvent(focusState: FocusState) {
        // Told after it has left: [onDetach] has seen to it.
        if (!isAttached || focusState.isFocused == focused) return
        focused = focusState.isFocused
        val host = host ?: return
        if (focused) {
            host.focusedControl = this
            place = currentPlace()
        } else {
            // Nothing focused now is a drop: the control is leaving, or was disabled.
            val dropped = host.returned === this && !host.appFocus.held
            letGo()
            if (dropped) host.left = place
        }
    }

    override fun onDetach() {
        val host = host
        // Gone with the focus it was given back, before its focus target told it.
        val dropped = focused && host?.returned === this
        letGo()
        if (dropped) host.left = place
        focused = false
        anchor = null
        this.host = null
    }

    fun currentPlace(): ControlPlace? = if (isAttached) ControlPlace(screen, layer, item, requireLayoutCoordinates().boundsInRoot()) else null

    /** Focus to the control; false once it has left, or while it is disabled. */
    fun takeFocus(): Boolean = isAttached && requestFocus()

    fun isIn(item: PinnableContainer?): Boolean = item == null || this.item === item

    /** How far the control's centre is from [bounds]' (root pixels); null while it isn't on view. */
    fun distanceTo(bounds: Rect): Float? {
        if (!isAttached) return null
        val coordinates = requireLayoutCoordinates()
        if (coordinates.boundsInWindow().isEmpty) return null
        return (coordinates.boundsInRoot().center - bounds.center).getDistance()
    }
}

/** A control's screen, overlay, lazy list item (its row) and bounds in the root (pixels). */
internal class ControlPlace(
    private val screen: ScreenFocus?,
    private val layer: FocusLayerState?,
    private val item: PinnableContainer?,
    private val bounds: Rect,
) {
    /**
     * Focus to the opener nearest this place on its screen and in its overlay, one in the same row first: what replaced
     * the control can move the row too.
     */
    fun nearest(): OpenerNode? {
        val anchor = screen?.anchor ?: return null
        val candidates = ArrayList<Pair<OpenerNode, Float>>()
        anchor.traverseDescendants(OpenerKey) { node ->
            if (node is OpenerNode && node.isOpener && node.screen === screen && node.layer === layer) {
                node.distanceTo(bounds)?.let { candidates += node to it }
            }
            TraverseDescendantsAction.ContinueTraversal
        }
        candidates.sortWith(compareBy({ (node, _) -> !node.isIn(item) }, { (_, distance) -> distance }))
        return candidates.firstOrNull { (node, _) -> node.takeFocus() }?.first
    }
}

/** An element that had focus ([FocusHost.focusedPlace]). */
public class FocusPlace internal constructor(
    private val host: FocusHost,
    private val layer: FocusLayerState?,
    private val memory: FocusMemory?,
    private val key: String?,
    private val control: OpenerNode?,
) {
    private val attachment = control?.attachment
    private val place = control?.currentPlace()

    /**
     * Gives focus back as an overlay that closes does: to the element, else, once it is gone, to the control nearest
     * its place, else to its screen's fallback, else to the screen on view.
     */
    public fun returnFocus() {
        host.giveBack(this, leave = true)
    }

    /** The overlay focus was in has closed since: focus goes to its own opener. */
    private val closedOver: Boolean get() = layer?.isOpen == false

    /** Focus to the element itself; false while it can't take it (gone, or still disabled). */
    internal fun exact(): Boolean {
        if (closedOver) return layer?.opener?.exact() == true
        // The key first, as a list may show its element elsewhere now. One that follows the control's value (a chip's) is
        // gone with what the overlay picked, but the control isn't.
        if (key != null && memory?.focus(key) == true) return true
        if (control == null || control.attachment != attachment || !control.takeFocus()) return false
        if (memory == null) host.returned = control
        return true
    }

    /**
     * Focus to the element, else to the control nearest its place (for a card taken out of its row, the one that slid
     * there), else to its [memory]'s fallback.
     */
    internal fun restore(): Boolean {
        if (closedOver) return layer?.opener?.restore() == true
        if (exact()) return true
        host.returned = place?.nearest() ?: return memory?.fallback?.let(memory::place) == true
        return true
    }
}

/**
 * Holds focus between an overlay closing and focus going back: a focus target of no size, which takes focus only while
 * asked to.
 */
internal class FocusHolder(private val appFocus: AppFocus) {
    private val requester = FocusRequester()
    private var armed = false

    /** Whether it has focus; read in composition ([FocusHostBox]). */
    var held by mutableStateOf(false)
        private set

    val modifier: Modifier = Modifier
        .onFocusChanged { state ->
            held = state.isFocused
            if (!held) armed = false
            appFocus.rest(this, held)
        }
        .focusRequester(requester)
        .focusProperties { canFocus = armed }
        .focusTarget()

    fun take() {
        armed = true
        if (!requester.requestFocus()) armed = false
    }
}
