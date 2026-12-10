# kmp-kit

Kotlin libraries for media apps on Android, the desktop JVM and Apple platforms, taken from the Tortuga and Plezy apps.

| Library | Coordinates | What it is |
|---|---|---|
| `desktop-platform/` | `dev.edde746:desktop-platform:0.1.0` | Windows and Linux system services for JVM desktop apps, over the JDK's FFM API and D-Bus: media controls (SMTC, MPRIS), secret stores, keeping the display awake, display changes, single instance, Discord IPC and presence, file dialogs |
| `trackers/` | `dev.edde746:trackers:0.1.0` | Trakt, Simkl, MyAnimeList, AniList and MDBList API clients for Kotlin Multiplatform (Android, JVM, iOS, macOS, tvOS) |
| `compose-focus/` | `dev.edde746:compose-focus:0.1.0` | D-pad, remote and keyboard focus for Compose Multiplatform on Android and the desktop JVM |
| `strings-gradle-plugin/` | plugin `dev.edde746.strings`, version `0.1.0` | Gradle plugin that generates Kotlin string accessors with CLDR plurals from `<locale>.i18n.json` files |

The coordinates resolve from Maven Central once `0.1.0` is released.

## Use

```kotlin
dependencies {
    implementation("dev.edde746:trackers:0.1.0")
}
```

`desktop-platform` needs JDK 25 and an app run with `--enable-native-access=ALL-UNNAMED`. On Linux the app adds
`com.github.hypfvieh:dbus-java-core` and `com.github.hypfvieh:dbus-java-transport-native-unixsocket` to its runtime for
the media controls, the screen saver inhibition and the file chooser portal; a Windows build ships without them.

The strings plugin, with `mavenCentral()` among the plugin repositories in `settings.gradle.kts`:

```kotlin
plugins {
    id("dev.edde746.strings") version "0.1.0"
}

strings {
    sourceDir.set(layout.projectDirectory.dir("i18n"))
    packageName.set("com.example.strings")
    objectName.set("T")
    baseLocale.set("en")
}
```

A key that is a Swift keyword or an `NSObject` member name (`copy`, `description`, `repeat`) keeps its name in Kotlin
and is read as `<key>Text` in Swift (`@ObjCName("copyText")`); its group may not also hold a `<key>Text` key.

## Build

`./gradlew build` builds every library and runs its tests; the Apple targets need macOS with Xcode. JDK 25 and 27 are
the toolchains; Gradle downloads them when the machine lacks them. `./gradlew publishToMavenLocal` installs the
libraries in `~/.m2` without signing them.

## Releases

All libraries share one version, `kit.version` in `gradle.properties`. To release, set `kit.version`, commit it to
`main` and push the tag `v<version>` (for `0.2.0`: `git tag v0.2.0 && git push origin v0.2.0`). The publish workflow
checks the tag against `kit.version`, runs the tests and publishes every library to Maven Central, signed. A version
on Maven Central can't be removed or replaced.

## Licence

GPL-3.0 ([LICENSE](LICENSE)).
