# kit (draft)

Kotlin libraries shared by Tortuga and Plezy, drafted from Tortuga's code. Local only: no remote, nothing published
beyond the draft Maven repository beside this checkout. "kit" is a placeholder name.

| Library | Artifact | What it is |
|---|---|---|
| `desktop-platform/` | `com.edde746:desktop-platform` | Windows and Linux system services over the JDK's FFM API and D-Bus: media controls (SMTC, MPRIS), secret stores, display awake, single instance, Discord IPC, file dialogs |
| `trackers/` | `com.edde746:trackers` | Trakt, Simkl, MyAnimeList, AniList and MDBList clients (KMP) |
| `compose-focus/` | `com.edde746:compose-focus` | D-pad and keyboard focus for Compose Multiplatform |
| `strings-gradle-plugin/` | `com.edde746:strings-gradle-plugin` | Kotlin string accessors from `*.i18n.json`, with CLDR plurals |

Build and publish to `../maven`: `./gradlew publishAllPublicationsToDraftRepository`.

Licence: GPL-3.0, as the apps; the licence the published libraries take is still open.
