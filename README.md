# kmp-kit

Kotlin libraries for media apps on Android, the desktop JVM and Apple platforms, taken from the Tortuga and Plezy apps.

| Library | Coordinates | What it is |
|---|---|---|
| `desktop-platform/` | `dev.edde746:desktop-platform:0.3.0` | Windows and Linux (Wayland) system services for JVM desktop apps, over the JDK's FFM API and D-Bus, on a window's native handles and without AWT: media controls (SMTC, MPRIS), secret stores, keeping the display awake, display changes, single instance, Discord IPC and presence, file dialogs ([below](#desktop-platform)) |
| `wayland-touch/` | `dev.edde746:wayland-touch:0.3.0` | Touch screens for Compose Multiplatform's AWT desktop panels on JetBrains Runtime's Wayland toolkit, which gives AWT no touch: read from the toolkit's own Wayland connection over the JDK's FFM API and handed to Compose as touch pointers ([below](#wayland-touch)) |
| `trackers/` | `dev.edde746:trackers:0.3.0` | Trakt, Simkl, MyAnimeList, AniList and MDBList API clients for Kotlin Multiplatform (Android, JVM, iOS, macOS, tvOS); setup in [trackers/README.md](trackers/README.md) |
| `compose-focus/` | `dev.edde746:compose-focus:0.3.0` | D-pad, remote and keyboard focus for Compose Multiplatform on Android and the desktop JVM; setup in [compose-focus/README.md](compose-focus/README.md) |
| `strings-gradle-plugin/` | plugin `dev.edde746.strings` `0.3.0` (`dev.edde746:strings-gradle-plugin:0.3.0`) | Gradle plugin that generates Kotlin string accessors, with CLDR plural rules, from `<locale>.i18n.json` files ([below](#strings)) |

The coordinates resolve from the Maven repository https://maven.edde746.dev/ ([edde746/maven](https://github.com/edde746/maven)).

## Requirements

- **Kotlin 2.4.x.** The multiplatform libraries' metadata and Apple klibs are Kotlin 2.4's, and a klib binds its
  consumers to its Kotlin: a consumer builds with the Kotlin Gradle plugin 2.4.x. An Android project on AGP's built-in
  Kotlin puts `org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21` on its build classpath, or AGP's older Kotlin rejects
  the libraries (`binary version 2.4.0, expected …`).
- **Repositories:** https://maven.edde746.dev/ for `dev.edde746`, `mavenCentral()` and `google()` for the rest.
  Compose Multiplatform and AndroidX, which `compose-focus` and the Android variants depend on, are partly on Google's
  Maven repository.
- **Targets:** `trackers` has Android, the JVM and Apple's `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64`,
  `tvosArm64` and `tvosSimulatorArm64` (no x64 simulators); `compose-focus` has Android and the desktop JVM;
  `desktop-platform` and `wayland-touch` are JVM libraries.
- **Android:** `minSdk` 25. Each AAR states the `compileSdk` it needs:
  `trackers` 25 or newer, `compose-focus` 37.1 or newer (Compose UI 1.13's own requirement).
- **JVM:** 17 or newer for `trackers` and `compose-focus`. `desktop-platform` needs JDK 25 and an app run with
  `--enable-native-access=ALL-UNNAMED`; it uses nothing of `java.desktop`. On Linux the media
  controls (MPRIS), the screen saver inhibition and the file chooser portal need dbus-java 5.2: depend on the library's
  `linux` feature, which brings `dbus-java-core` and
  `dbus-java-transport-native-unixsocket` (the POM lists both as optional):
  `implementation("dev.edde746:desktop-platform:0.3.0") { capabilities { requireCapability("dev.edde746:desktop-platform-linux") } }`.
  A Windows-only build depends on it plainly and ships without dbus-java; the Linux classes' constructors name what is
  missing.
- **Maven or other non-Gradle JVM builds** don't read Gradle's module metadata, so they name the JVM artifact of a
  multiplatform library themselves: `dev.edde746:trackers-jvm`, `dev.edde746:compose-focus-jvm`.
- **Compose Multiplatform 1.13.0** for `compose-focus`, whose API includes Compose's types.
- **The strings plugin:** Gradle 9.0 or newer, on JDK 17 or newer.
- **GPL-3.0-only**, as below: an app that ships a library is under the GPL too.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter { includeGroup("dev.edde746") }
        }
        google()
        mavenCentral()
    }
}

// build.gradle.kts
dependencies {
    implementation("dev.edde746:trackers:0.3.0")
}
```

## Desktop platform

`desktop-platform` works on a window's native handles, which a window host gives (compose-dcomp's
`DirectCompositionWindowScope`: `hwnd` on Windows; `nativeDisplayHandle` and `nativeSurfaceHandle` under Wayland), and
answers the app on the thread it names (compose-dcomp's `runOnUiThread`):

```kotlin
val onUiThread = Executor { task -> scope.runOnUiThread(task::run) }
val window = if (windows) DialogParent.Win32(scope.hwnd) else DialogParent.Wayland(scope.nativeDisplayHandle, scope.nativeSurfaceHandle)

// The system's file dialogs, modal over the window; any thread, the answer comes on onUiThread.
FileDialogs(answers = onUiThread).chooseSaveFile(window, "Export", "library.json", FileType("JSON", "json"),
    answered = { file -> /* null: cancelled */ }, failed = { error -> })

// The OS media controls; their commands run on onUiThread.
val controls: MediaSession = if (windows) WindowsMediaControls(artwork, window = { scope.hwnd }, dispatcher = onUiThread)
else LinuxMediaControls("org.example.app", "Example", artwork, raise = {}, dispatcher = onUiThread)

// The display stays awake while a video plays; any thread.
val awake: DisplayAwake = if (windows) WindowsDisplayAwake() else LinuxDisplayAwake("Example", "Playing a video")
```

- **File dialogs** are the system's own. On Windows the common item dialog (`IFileOpenDialog`, `IFileSaveDialog`, COM
  over FFM) runs on a thread of its own, owned by the window's HWND, which it disables while it shows; the window's
  thread keeps pumping its messages. On Linux the desktop portal's file chooser (`org.freedesktop.portal.FileChooser`),
  inside a Flatpak and outside it alike, parented to the window by its xdg-foreign handle (`zxdg_exporter_v2` on the
  app's own Wayland connection, an event queue of its own); a compositor without xdg-foreign shows the dialog on its
  own. X11 isn't supported. A dialog with a type lists that type's files; Windows gives a save dialog's name typed
  without an extension the type's first.
- **Media controls** take the dispatcher of their commands; there is no default thread.
- **`WindowsDisplayAwake`** sets the execution state on a thread of its own that lives as long as the process (the
  state is a thread's), as `LinuxDisplayAwake` calls the bus on its own; both take calls from any thread.

## Wayland touch

For AWT apps; a window host that reads `wl_touch` itself (compose-dcomp) needs nothing of it. JetBrains Runtime's
Wayland toolkit (`sun.awt.wl.WLToolkit`) asks the compositor for a seat's pointer and keyboard,
never its touch, so a Compose app on it gets nothing from a touch screen. `WaylandTouch.install(panel)` reads the touch
itself, on the toolkit's own `wl_display` (an event queue, a registry and a `wl_touch` per seat of its own, on a daemon
thread), and sends each touch to the `ComposePanel` whose window it lands on as Compose's touch pointers, so taps, long
presses, drags, scrolling with its fling and multi-finger gestures work as on any touch screen:

```kotlin
val window = JFrame()
val panel = ComposePanel()
window.contentPane.add(panel)
WaylandTouch.install(panel) // on the AWT event thread; nothing outside the Wayland toolkit
```

- **JVM:** JDK 25 (JetBrains Runtime 25 for its Wayland toolkit), run with `--enable-native-access=ALL-UNNAMED`,
  `--add-exports=java.desktop/sun.awt=ALL-UNNAMED` and `--add-exports=java.desktop/sun.awt.wl=ALL-UNNAMED`.
- **Compose Multiplatform 1.13.0:** the panel's scene is Compose's internal API (`ComposeScene.sendPointerEvent`,
  reached through the panel by reflection).
- `install` never throws: a JVM lacking any of the above, a Wayland connection it can't read and any later failure to
  reach the toolkit or a scene go to its `DesktopLog`, and the app runs on without touch.
- A panel gets touch while it is displayable; once its window is disposed it is forgotten, and a gesture on it ends.
- Each event a scene gets carries all of its pointers down, as Compose expects: a touch event a mouse button held too.
  While a finger is down on a panel, the mouse events of its window with a button down go to its scene with the
  fingers, and those of a mouse only hovering go nowhere (an `EventQueue` of the library's, pushed by the first
  `install`, sees AWT's mouse events first). A touch starting under a hovering mouse has the mouse leave the scene, as
  the compositor hides it; it comes back with its next move.
- A seat without touch costs nothing; one that gains touch later (a screen plugged in) is read from then on. A touch
  on a window without an installed panel is dropped.

## Strings

The plugin reads a folder of `<locale>.i18n.json` files, in slang's layout, and generates an object with an accessor
per string. It is in the same Maven repository (its marker in the group `dev.edde746.strings`), so that goes among the
plugin repositories:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter {
                includeGroup("dev.edde746")
                includeGroup("dev.edde746.strings")
            }
        }
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts of a Kotlin Multiplatform, Kotlin JVM or Android module
plugins {
    kotlin("multiplatform") version "2.4.21"
    id("dev.edde746.strings") version "0.3.0"
}

strings {
    sourceDir.set(layout.projectDirectory.dir("i18n"))
    packageName.set("com.example.strings")
    objectName.set("T")
    baseLocale.set("en")
}
```

`i18n/en.i18n.json`, the base:

```json
{
  "player": {
    "play": "Play",
    "position": "${position} of ${duration}"
  },
  "files": { "one": "${n} file", "other": "${n} files" }
}
```

`i18n/pl.i18n.json`:

```json
{
  "player": {
    "play": "Odtwórz",
    "position": "${position} z ${duration}"
  },
  "files": { "one": "${n} plik", "few": "${n} pliki", "many": "${n} plików", "other": "${n} pliku" }
}
```

```kotlin
import com.example.strings.T

T.locale = "pl-PL"
T.player.play                     // "Odtwórz"
T.player.position("1:00", "2:00") // "1:00 z 2:00"
T.files(5)                        // "5 plików"
T.files(22)                       // "22 pliki"
```

`consumer-check/kmp` builds this example.

- `generateStrings` writes the accessors and the runtime they call (`LocaleTable.kt`: the locale lookup and
  `PluralCategory`) into `build/generated/strings/kotlin`, with nothing but the standard library. The plugin adds that
  folder to the sources itself: to `commonMain` with Kotlin Multiplatform, to `main` with Kotlin JVM, to every variant
  of an Android app or library through AGP's variant API (AGP 9's built-in Kotlin). Compiling runs the generator.
- Each string comes from the most specific locale file that has it, else from the base locale; an empty string counts
  as missing. A file for the tag itself comes first (`zh-TW` reads `zh-TW`, then `zh-Hant`), then those of CLDR's
  parent locales (`pt-AO` reads `pt-PT`, then `pt`); Chinese of Taiwan, Hong Kong and Macao falls back as Traditional,
  never to `zh`. The base ends the lookup where it meets it: with an `en-US` base and an `en` file, `en-US` reads the
  base and `en-AU` reads `en`. A language with only regional files (`fr-CA`) serves all of its regions.
- Plurals take the count first (`n: Int`) and choose a form by the CLDR 48 integer plural rules of the language the
  chosen text is written in. A locale whose plurals have forms besides `other` needs a language CLDR has rules for.
- The accessors are `public` and state their types, so a module in strict explicit API mode compiles them.
  `Locales` (internal, in the same package) offers `available` (the locale files, the base first), `resolve(tag)` (the
  file a tag reads first) and `hasStrings(tag)`, for a language picker. The package is the module's own: the runtime
  is internal to it.
- File names are language tags: a 2-3 letter language, then subtags of 1-8 letters or digits, `-` or `_` between
  them (`en`, `pt-BR`, `zh_Hant`). Keys and parameters are Kotlin names (`[a-z][A-Za-z0-9_]*`, no keywords);
  `objectName` is a class name (`[A-Z][A-Za-z0-9_]*`) other than the standard library's that the generated code uses
  (`String`, `Int`, `List`, …); every generated class needs a name of its own, ignoring case.

Settings beyond the four above:

| Setting | Default | What it does |
|---|---|---|
| `locales` | every file | The locales to read, by tag (`listOf("en", "de")`); each must have its file. |
| `interpolation` | `Interpolation.BRACES` | `BRACES`: `${name}` is a parameter and everything else is text. `DART`, slang's default: `$name` is one too, `\$` is a literal `$`, any other backslash fails. Slang's linked translations (`@:key`) always fail. |
| `swiftNames` | on with an Apple target | A key that is a Swift keyword or an `NSObject` member (`copy`, `description`, `default`) keeps its Kotlin name and is read as `<key>Text` in Swift (`@ObjCName("copyText")`); its group may not also hold `<key>Text`. |
| `infoPlistKeys` | none | Info.plist key → string path (`"NSLocalNetworkUsageDescription" to "app.localNetworkUsage"`), for `generateInfoPlistStrings`. |

`generateInfoPlistStrings` writes `build/generated/strings/apple/<locale>.lproj/InfoPlist.strings` for those keys,
falling back to the base locale. Nothing adds them to an app: the Apple app's project lists the `.lproj` folders among
its bundle's resources (an Xcode build phase that copies them, or an XcodeGen `sources` entry with
`buildPhase: resources`), and its Info.plist holds the base text as each key's value.

`checkTranslations` fails, listing them per locale, on the base strings a translation lacks. Nothing runs it unless a
build asks: `./gradlew checkTranslations`, or `tasks.named("check") { dependsOn("checkTranslations") }`.

## Build

`./gradlew build` builds every library and runs its tests, and checks each library's public ABI against its committed
dump in `<library>/api/`; the Apple targets need macOS with Xcode. JDK 25 and 27 are the toolchains; Gradle downloads
them when the machine lacks them. After a deliberate API change, `./gradlew updateKotlinAbi` rewrites the dumps.

`./gradlew publishToMavenLocal -Dmaven.repo.local=<folder>` stages the libraries, unsigned, in a Maven repository;
`./gradlew -p consumer-check build -PkitRepo=<folder>` then builds a JVM app, a multiplatform library (with the Apple
targets on macOS) and an Android app against the staged artifacts and the strings plugin, and runs their checks. CI
does both for every push and pull request, and runs `desktop-platform`'s tests on Linux and Windows.

## Releases

All libraries share one version, `kit.version` in `gradle.properties`. A release is published to the Cloudflare R2
Maven repository served at https://maven.edde746.dev/ (via [edde746/maven](https://github.com/edde746/maven)'s
actions), and a published version is never replaced:

1. Set `kit.version`, merge it to `main` and wait for its `ci` run to pass.
2. Push the tag `v<version>` on that commit (for `0.2.0`: `git tag v0.2.0 && git push origin v0.2.0`). The publish
   workflow checks that the tag is `v<kit.version>`, that the commit is on `main` and that `ci` passed for it on
   `main`.
3. Approve the `release` environment. The workflow stages the libraries, builds the consumer check against them, pulls
   existing `maven-metadata.xml` files from R2, signs and stages the release, and uploads the new versioned files to R2
   with `If-None-Match: *` (updating `maven-metadata.xml` afterwards), listing the files in the run's summary.

The repository's settings this relies on:

- **Environment `release`** (Settings → Environments): required reviewers (the maintainers), deployments from tags
  matching `v*` only, and the secrets `R2_ENDPOINT`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` (bucket-scoped R2 API
  token for the `maven` bucket), `SIGNING_KEY` and `SIGNING_KEY_PASSWORD` as environment secrets. No repository-level
  copies of them.
- **Tag ruleset** on `refs/tags/v*`: restrict creation, update and deletion to the maintainers (bypass list), so no
  one else can make or move a release tag.
- **Branch ruleset** on `main`: pull requests required, with the `ci` jobs `build`, `desktop-linux` and
  `desktop-windows` as required status checks, and no force pushes or deletion.
- **Actions** (Settings → Actions → General): the `GITHUB_TOKEN` read-only by default; the workflows ask for what they
  need.

## Licence

GPL-3.0-only ([LICENSE](LICENSE), [NOTICE](NOTICE)). Every published archive carries both in
`META-INF/licenses/<library>/`. The strings plugin also contains Unicode CLDR data under the Unicode License V3
(`META-INF/licenses/strings-gradle-plugin/LICENSE-Unicode`).

What the strings plugin generates goes into the program that compiles it:

- The runtime (`LocaleTable.kt`) is the plugin's own code, under GPL-3.0-only: a program built with it is under the
  GPL, as with the libraries.
- When a catalog needs them, `Locales` holds plural rules and parent locales derived from the CLDR data. A program
  distributed with them, as source or binary, carries the Unicode License V3's copyright and permission notice (the
  plugin's `LICENSE-Unicode`) with its copies or in its documentation.
