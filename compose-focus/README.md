# compose-focus

D-pad, remote and keyboard focus for Compose Multiplatform apps on Android (phones, tablets, TV) and the desktop JVM:
focus that never sits nowhere, comes back where the user left it, returns to the control that opened a dialog, and
shows only while the user moves by keys.

```kotlin
dependencies {
    implementation("dev.edde746:compose-focus:0.3.2")
}
```

## Requirements

- Kotlin 2.4 and Compose Multiplatform 1.13.0 (`compose.runtime`, `compose.foundation` and `compose.ui` are part of
  the library's API).
- Android: `compileSdk` 37.1 or newer, as Compose UI 1.13 itself requires; `minSdk` 25.
- The desktop JVM: Java 17 or newer.
- GPL-3.0-only, as the rest of kmp-kit: an app that ships it is under the GPL too.

## Setting up an app

Place the focus host once around the app, with its overlays (dialogs, sheets) drawn in it:

```kotlin
val overlays = remember { mutableStateListOf<@Composable () -> Unit>() }
var lineHasFocus by remember { mutableStateOf(false) }
val host = remember { FocusHost(covered = { overlays.isNotEmpty() }, overlayFocused = { lineHasFocus }) }
val tv = input == PrimaryInput.Remote // input: the app's PrimaryInput, from its form factor or a setting
val visibility = remember(tv) { FocusVisibility(initial = tv) }

CompositionLocalProvider(
    LocalPrimaryInput provides input, // optional; see below
    LocalFocusLook provides look, // optional; see below
    LocalFocusVisibility provides visibility,
) {
    FocusHostBox(
        host,
        Modifier.fillMaxSize().trackFocusVisibility(visibility, tv).arrowKeyFocus(),
        overlays = { for (overlay in overlays) key(overlay) { FocusLayer { overlay() } } },
    ) {
        AppContent()
    }
}
```

`FocusHost` is the one place that knows which overlays are open, and reads it from the app's own overlay state:
`covered` while a modal overlay (one with a scrim) is open, `overlayFocused` while an overlay that covers nothing (a line
over the screens) has focus. While covered, the content keeps no focus of its own and a screen reader reaches only the
overlays. Where several overlays are open, keep a screen reader on the newest by clearing the semantics of the others;
only the app knows their order.

Draw each overlay in a `FocusLayer` of its own. While an overlay is open the newest layer is on top, and only the top
layer's `RestoreFocus` moves focus: a list that becomes ready behind a dialog, or under another sheet, leaves focus
where it is, while a sheet's own list takes it. Overlays drawn outside a `FocusLayer` share one layer.

An overlay takes part in three steps:

1. as it opens, before anything in it takes focus: `val opener = remember { LocalFocusHost.current?.opener() }`;
2. its card holds its own dropped focus: `Modifier.focusHomeGroup { card.requestFocus() }` before its focus group, and
   it moves focus into itself;
3. once it has left composition: `host.closed(opener, held)`, `held` being whether it had focus.

Back, the scrim's tap and the animations that open and close an overlay stay the app's: the library only moves focus.

### Input and look

`primaryInput()` is what the helpers that differ by device follow. By default it is the platform's: on Android
`Remote` on a television (its UI mode) and `Touch` elsewhere; on the desktop `Pointer`. Provide `LocalPrimaryInput`
where the app decides otherwise (a desktop app in a 10-foot layout provides `Remote`).

| | Android phone or tablet | Android TV | Desktop |
|---|---|---|---|
| `primaryInput()` | `Touch` | `Remote` | `Pointer` (or the app's `Remote` in a 10-foot layout) |
| `FocusVisibility(initial)` | `false` | `true` | `false` |
| `trackFocusVisibility(tv)` | `false` | `true` | `true` in a 10-foot layout |
| `rememberHitTarget()` | a 48 dp square (`side`: the theme's minimum) | nothing | nothing |
| `rememberKeyboardOnSelect()` | editable | waits for Select | editable |

On the desktop `trackFocusVisibility(…, hiddenCursor = …)` hides the mouse cursor over the app while focus shows, and
a move of the mouse hides focus again: pass the window host's cursor that draws nothing (compose-dcomp's
`Win32PointerIcons.None`). The library itself has no cursor of its own and uses nothing of AWT.

`LocalFocusLook` sets the ring and how much artwork and controls grow when focused, each on its own
(`FocusLook(artworkScale = 1.1f, controlScale = 1.06f)` for a TV); `animate = false` for reduced motion. Keep
`look.reach` of room around focusable elements, and pad lists by it, so nothing clips the growth.

### Screens and controls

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

- Give every control `Modifier.overlayOpener()` before its focus target, and the navigation
  `LocalOverlayOpeners provides false`.
- Draw focus with `focusRing` (artwork), `focusGrowth` (a control with a focused fill) or `focusInset` (a chip), and
  wrap the theme's indication in `FocusVisibleIndication` so its focus layer follows the same visibility.
- A shelf that hands focus on itself when its focused card leaves tells the host: `host.startHandOff(shelf)` until focus
  has moved, then `host.endHandOff(shelf)`.
