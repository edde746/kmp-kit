# compose-focus

D-pad, remote and keyboard focus for Compose Multiplatform apps on Android (phones, tablets, TV) and the desktop JVM:
focus that never sits nowhere, comes back where the user left it, returns to the control that opened a dialog, and
shows only while the user moves by keys.

```kotlin
dependencies {
    implementation("dev.edde746:compose-focus:0.6.0")
}
```

## Requirements

- Kotlin 2.4 and Compose Multiplatform 1.13.0 (`compose.runtime`, `compose.foundation` and `compose.ui` are part of
  the library's API).
- Android: `compileSdk` 37.1 or newer, as Compose UI 1.13 itself requires; `minSdk` 25.
- The desktop JVM: Java 17 or newer.
- GPL-3.0-only, as the rest of kmp-kit: an app that ships it is under the GPL too.

## Setting up an app

Place `FocusHostBox` once around the app, its overlays drawn in it:

```kotlin
val tv = input == PrimaryInput.Remote // input: the app's PrimaryInput, from its form factor or a setting
val visibility = remember(tv) { FocusVisibility(initial = tv) }

CompositionLocalProvider(
    LocalPrimaryInput provides input, // optional: see "Input and look"
    LocalFocusLook provides look, // see "Input and look"
    LocalFocusVisibility provides visibility,
) {
    FocusHostBox(
        Modifier.fillMaxSize().trackFocusVisibility(visibility, tv).arrowKeyFocus(),
        overlays = { for (overlay in overlays) key(overlay) { overlay() } }, // the app's own list
    ) {
        AppContent()
    }
}
```

## Overlays

Draw every overlay in a `FocusLayer`. As it opens, the element that has focus is its opener; as it closes, focus goes
back there. Once the opener is gone, focus goes to the control nearest its place, else to its screen's fallback. A
control in the same lazy list item (its row) comes before a nearer one elsewhere; one in another overlay, or with
`LocalOverlayOpeners` false, is left out. On a touch screen focus goes back to no element, so no text field raises the
keyboard; after a mouse click on the desktop only to the opener. Back, the scrim and the animations stay the app's.

| | `modal = true` | `modal = false` |
|---|---|---|
| For | a dialog, a sheet, a page over the whole app | a line over the screens, a menu in a popup |
| Focus | taken as it opens, kept inside, taken back when its control leaves or the overlay over it closes | the app moves it in; the keys may take it out |
| Under it | takes no focus, hidden from screen readers | as it was |

A dialog:

```kotlin
@Composable
fun ConfirmDialog(onClose: () -> Unit) {
    val cancel = remember { FocusRequester() }
    FocusLayer(modal = true, initialFocus = cancel) { // without initialFocus: its first control
        Column {
            Button("Confirm", onClose)
            Button("Cancel", onClose, Modifier.focusRequester(cancel))
        }
    }
}
```

A sheet that slides away: focus goes back as `open` turns false, while the sheet is still drawn.

```kotlin
@Composable
fun Sheet(open: Boolean, content: @Composable () -> Unit) {
    FocusLayer(modal = true, open = open) {
        AnimatedVisibility(open, enter = slideInVertically { it }, exit = slideOutVertically { it }) { content() }
    }
}
```

A menu in a popup, and any overlay drawn elsewhere than where it is asked for: remember its state where it is asked
for, which is when the opener still has focus.

```kotlin
@Composable
fun Menu(open: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val layer = rememberFocusLayerState(modal = false, open = open)
    if (!open) return
    Popup(onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        FocusLayer(layer, Modifier.arrowKeyFocus()) { Column { content() } }
    }
}

/** A dialog a screen asks for, drawn in the `overlays` of the FocusHostBox. */
@Composable
fun HostedDialog(content: @Composable () -> Unit) {
    val overlays = LocalOverlays.current // the app's own list, a mutableStateListOf
    val layer = rememberFocusLayerState(modal = true)
    val current by rememberUpdatedState(content)
    DisposableEffect(overlays) {
        val overlay: @Composable () -> Unit = { FocusLayer(layer) { current() } }
        overlays += overlay
        onDispose { overlays -= overlay }
    }
}
```

A line over the screens (a player's hand-off), which takes focus when the app says so and gives it back to where it was
then:

```kotlin
@Composable
fun PlayerLine(takesFocus: Boolean) {
    val play = remember { FocusRequester() }
    FocusLayer(modal = false) { Button("Play here", modifier = Modifier.focusRequester(play)) }
    LaunchedEffect(takesFocus) { if (takesFocus) play.requestFocus() }
}
```

A page over the whole app may be drawn in the content itself. The layer then keeps focus as any modal one, but can't
hide the rest of the content from screen readers:

```kotlin
@Composable
fun Page(content: @Composable () -> Unit) {
    FocusLayer(modal = true, Modifier.fillMaxSize()) { content() }
}
```

Overlays nest: the one opened last is on top, and each gives focus back to the one under it. `FocusHost.isOverlayOpen`
(`LocalFocusHost`) says whether one owns focus, for keys that act on the screens. Key handling that a layer needs also
while its list is loading goes on the `FocusLayer`'s `modifier`: the layer has focus itself then.

## Screens and controls

```kotlin
val screen = remember { ScreenFocus(onView = { route == stack.last() && !sheetOpen }) }
Box(screen.modifier.focusGate(screen.onView)) {
    CompositionLocalProvider(LocalScreenFocus provides screen) {
        val memory = rememberFocusMemory()
        LazyColumn { items(rows, key = { it.id }) { Row(it, Modifier.rememberFocus(memory, it.id)) } }
        RestoreFocus(memory, ready = rows.isNotEmpty(), fallback = rows.firstOrNull()?.id)
    }
}
```

- `RestoreFocus` works in an overlay's own list too. It never takes focus from the user or from an overlay on top.
- Give every control `Modifier.overlayOpener()` before its focus target, and the navigation
  `LocalOverlayOpeners provides false`.
- Draw focus with `focusRing` (artwork), `focusGrowth` (a control with a focused fill) or `focusInset` (a chip), and
  wrap the theme's indication in `FocusVisibleIndication` so its focus layer follows the same visibility.
- A shelf that hands focus on itself when its focused card leaves tells the host: `host.startHandOff(shelf)` until focus
  has moved, then `host.endHandOff(shelf)`.
- A navigation column that gives Right back to the card it was entered from keeps `host.focusedPlace()` as focus leaves
  the screen, and calls its `returnFocus()`.

## Input and look

The helpers that differ by device follow `primaryInput()`: the platform's, or what the app provides as
`LocalPrimaryInput` (a desktop app in a 10-foot layout provides `Remote`).

| | Android phone or tablet | Android TV | Desktop |
|---|---|---|---|
| `primaryInput()` | `Touch` | `Remote` | `Pointer` (or the app's `Remote` in a 10-foot layout) |
| `FocusVisibility(initial)` | `false` | `true` | `false` |
| `trackFocusVisibility(tv)` | `false` | `true` | `true` in a 10-foot layout |
| `rememberHitTarget()` | a 48 dp square (`side`: the theme's minimum) | nothing | nothing |
| `rememberKeyboardOnSelect()` | editable | waits for Select | editable |

On the desktop `trackFocusVisibility(…, hiddenCursor = …)` hides the mouse cursor while focus shows: pass the window
host's cursor that draws nothing (compose-dcomp's `Win32PointerIcons.None`). A game controller the app reads itself
reports its input with `FocusVisibility.reportNonPointerInput()`.

`LocalFocusLook` sets the ring and how much artwork and controls grow when focused, each on its own
(`FocusLook(ringColor = LocalContentColor, artworkScale = 1.1f, controlScale = 1.06f)` for a TV); `animate = false` for
reduced motion. Keep `look.reach` of room around focusable elements, and pad lists by it, so nothing clips the growth.
