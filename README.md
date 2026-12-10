# kmp-kit

Kotlin libraries for media apps on Android, the desktop JVM and Apple platforms, taken from the Tortuga and Plezy apps.

| Library | Coordinates | What it is |
|---|---|---|
| `desktop-platform/` | `dev.edde746:desktop-platform:0.1.0` | Windows and Linux system services for JVM desktop apps, over the JDK's FFM API and D-Bus: media controls (SMTC, MPRIS), secret stores, keeping the display awake, display changes, single instance, Discord IPC and presence, file dialogs |
| `trackers/` | `dev.edde746:trackers:0.1.0` | Trakt, Simkl, MyAnimeList, AniList and MDBList API clients for Kotlin Multiplatform (Android, JVM, iOS, macOS, tvOS); setup in [trackers/README.md](trackers/README.md) |
| `compose-focus/` | `dev.edde746:compose-focus:0.1.0` | D-pad, remote and keyboard focus for Compose Multiplatform on Android and the desktop JVM; setup in [compose-focus/README.md](compose-focus/README.md) |
| `strings-gradle-plugin/` | plugin `dev.edde746.strings` `0.1.0` (`dev.edde746:strings-gradle-plugin:0.1.0`) | Gradle plugin that generates Kotlin string accessors, with CLDR plural rules, from `<locale>.i18n.json` files ([below](#strings)) |

The coordinates resolve from Maven Central once `0.1.0` is released.

## Requirements

- **Kotlin 2.4.x.** The multiplatform libraries' metadata and Apple klibs are Kotlin 2.4's, and a klib binds its
  consumers to its Kotlin: a consumer builds with the Kotlin Gradle plugin 2.4.x. An Android project on AGP's built-in
  Kotlin puts `org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21` on its build classpath, or AGP's older Kotlin rejects
  the libraries (`binary version 2.4.0, expected …`).
- **Repositories:** `mavenCentral()` and `google()`. Compose Multiplatform and AndroidX, which `compose-focus` and the
  Android variants depend on, are partly on Google's Maven repository.
- **Targets:** `trackers` has Android, the JVM and Apple's `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64`,
  `tvosArm64` and `tvosSimulatorArm64` (no x64 simulators); `compose-focus` has Android and the desktop JVM;
  `desktop-platform` is a JVM library.
- **Android:** `minSdk` 25. Each AAR states the `compileSdk` it needs:
  `trackers` 25 or newer, `compose-focus` 37 or newer (Compose UI 1.12's own requirement).
- **JVM:** 17 or newer for `trackers` and `compose-focus`. `desktop-platform` needs JDK 25 and an app run with
  `--enable-native-access=ALL-UNNAMED`. `DesktopWindow`, and `FileDialogs`' portal dialogs in a Flatpak, reach AWT's
  native windows and need `--add-exports=java.desktop/sun.awt=ALL-UNNAMED` too, plus
  `--add-exports=java.desktop/sun.awt.windows=ALL-UNNAMED` on Windows and `--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED`
  on Linux; without them those calls fail with an `IllegalStateException` naming the missing flag. On Linux the media
  controls (MPRIS), the screen saver inhibition and the file chooser portal need dbus-java 5.2: depend on the library's
  `linux` feature, which brings `dbus-java-core` and
  `dbus-java-transport-native-unixsocket` (the POM lists both as optional):
  `implementation("dev.edde746:desktop-platform:0.1.0") { capabilities { requireCapability("dev.edde746:desktop-platform-linux") } }`.
  A Windows-only build depends on it plainly and ships without dbus-java; the Linux classes' constructors name what is
  missing.
- **Maven or other non-Gradle JVM builds** don't read Gradle's module metadata, so they name the JVM artifact of a
  multiplatform library themselves: `dev.edde746:trackers-jvm`, `dev.edde746:compose-focus-jvm`.
- **Compose Multiplatform 1.12.1** for `compose-focus`, whose API includes Compose's types.
- **The strings plugin:** Gradle 9.0 or newer, on JDK 17 or newer.
- **GPL-3.0-only**, as below: an app that ships a library is under the GPL too.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

// build.gradle.kts
dependencies {
    implementation("dev.edde746:trackers:0.1.0")
}
```

## Strings

The plugin reads a folder of `<locale>.i18n.json` files, in slang's layout, and generates an object with an accessor
per string. It is on Maven Central, so `mavenCentral()` goes among the plugin repositories:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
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
    id("dev.edde746.strings") version "0.1.0"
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

All libraries share one version, `kit.version` in `gradle.properties`. A version on Maven Central can't be removed or
replaced, so a release goes public only by hand, at the end of these steps:

1. Set `kit.version`, merge it to `main` and wait for its `ci` run to pass.
2. Push the tag `v<version>` on that commit (for `0.2.0`: `git tag v0.2.0 && git push origin v0.2.0`). The publish
   workflow checks that the tag is `v<kit.version>`, that the commit is on `main` and that `ci` passed for it on
   `main`.
3. Approve the `release` environment. The workflow stages the libraries, builds the consumer check against them and
   uploads one signed, user-managed deployment to Maven Central. It doesn't wait for Central to validate it.
4. Take the deployment's id from the log of the run's `Upload to Maven Central` step (`Uploaded bundle to Central
   Portal as USER_MANAGED, deployment id: <id>`), and its files from the `List the uploaded deployment` step (also in
   the run's summary).
5. On central.sonatype.com, Publish → Deployments, open the deployment with that id and wait until its status is
   `VALIDATED`. If it is `FAILED`, drop it and fix the cause before uploading again: nothing of it is public.
6. Check the deployment's files against the listed ones: the same paths and nothing else, all at `<version>`, every
   `.jar`, `.aar`, `.klib`, `.pom` and `.module` with its `.asc` signature.
7. Publish that deployment, the one with that id.

The repository's settings this relies on:

- **Environment `release`** (Settings → Environments): required reviewers (the maintainers), deployments from tags
  matching `v*` only, and the secrets `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY` and
  `SIGNING_KEY_PASSWORD` as environment secrets. No repository-level copies of them.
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
