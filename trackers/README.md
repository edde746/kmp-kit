# trackers

Trakt, Simkl, MyAnimeList, AniList and MDBList API clients for Kotlin Multiplatform, over Ktor: sign-in, watched
history and scrobbles, ratings, watchlists and the lists the services offer. The library keeps no tokens and stores
nothing; the app owns its client registrations, its accounts' tokens and when writes go out.

## Requirements

- Kotlin 2.4.x. The Apple targets are Kotlin/Native klibs, which bind their consumers to the Kotlin they were built
  with.
- Android: minSdk 25; any compileSdk from 25 on.
- Apple: `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64`, `tvosArm64`, `tvosSimulatorArm64`; no x64
  simulators. The tests run on the JVM, the Android host, and the arm64 simulators and macOS; `macosX64` is built from
  the same common code but its tests need an Intel Mac, so they don't run in CI.
- A Ktor client engine of the app's choice (OkHttp, Darwin, CIO, …). The library depends on `ktor-client-core` only.
- GPL-3.0.

## Setup

```kotlin
val setup = TrackerSetup(
    http = HttpClient(OkHttp),               // the app's client; the library never closes it
    app = TrackerApp("my-app", "1.4.0"),      // sent as the User-Agent, and to Simkl as its app name
    logger = { level, message -> println("$level $message") },
)
val trakt = TraktProvider(setup, clientId = "…")                 // clientSecret only for registrations that need one
val simkl = SimklProvider(setup, clientId = "…")                 // legacyClientId for AUTH V1 tokens still in use
val mdblist = trackerProvider(setup, TrackerService.MDBLIST, clientId = "…")
val anilist = AnilistProvider(setup)
```

Each provider holds its service's rate-limit state (Simkl's holds and write pacing, Trakt's unauthenticated quota):
make one per service and share it.

### Accounts and tokens

The app implements `TrackerCredentials` for each connected account over wherever it keeps that account's
`TrackerSession` (it is `@Serializable`). The library asks it for the token before every request; after a 401 it
calls `refreshAfterUnauthorized`, which refreshes once for every caller at a time with the provider's `refresher` and
stores the rotated session (Trakt, Simkl, MDBList and MyAnimeList rotate their refresh tokens: keep the new one, or
the account is lost on the next refresh). `invalidate` drops a session the service declared dead. A session's
`needsRefresh(now)` says when to refresh ahead of a request. `TrackerSession.toString()` leaves the tokens out.

On disconnect, `provider.revoke(session)` ends the grant at the service (best effort).

### Sign-in

- **Device code** (Trakt, Simkl, MDBList): `signIn` is a `TrackerSignIn.DeviceCode`. Show the grant's `userCode` and
  `verificationUrl` (or `verificationUrlComplete`, where the service prefills the code), poll with
  `DeviceCodePoller.poll(grant) { signIn.probe(grant) }`, then turn the `DevicePoll.Success` token into a session with
  `signIn.session(token)`. The poller keeps the service's interval, widens it on a slow-down or a 429's Retry-After,
  and ends with `Expired` when the code does.
- **OAuth relay** (MyAnimeList with PKCE, AniList): `signIn` is a `TrackerSignIn.Relay`. The browser round-trip goes
  through a relay the app runs (`OAuthRelay`); its `RelayResult` becomes a session with `signIn.session(result)`.

`signIn.session` fails with `TrackerException.SignIn` when the answer can't make a lasting session (no refresh token,
no expiry) or the grant can't write (a read-only Simkl grant).

### Writes and rate limits

Trackers don't pace their own writes (Simkl excepted, which spaces its writes a second apart inside the provider).
Send every write for one account and service through one `ServiceChannel`:

```kotlin
val channel = ServiceChannel(appScope, TrackerService.TRAKT, logger)
channel.submit(ScrobbleState.STOP, tracker.writeSpacing) {
    try {
        (tracker as RealtimeScrobble).scrobble(context, ScrobbleState.STOP, progress)
        SendResult.SENT
    } catch (e: TrackerException.RateLimited) {
        SendResult.retryAfter(e.retryAfterSeconds?.seconds ?: 60.seconds)
    }
}
```

The channel sends one write at a time, in order, waits `writeSpacing` (or the service's Retry-After) after each, and
sheds superseded playback reports in a burst. `isTransientTrackerFailure(e)` tells a failure worth retrying later from
one that answered the write. Cancelling the channel's scope stops it.

### Other requests

For what the trackers, catalogs and ratings don't cover (search, people, detail records), `provider.client(credentials)`
sends the account's own requests the way the library sends its own: token and refresh, registration, user agent, body
cap, log redaction and the service's limits (Simkl's hold and write pacing are shared with the provider's calls).

```kotlin
val answer = trakt.client(credentials).get("/search/movie,show", "query=dune&limit=10")
val pages = answer.headers["X-Pagination-Page-Count"]
val results = answer.json // the app parses it
```

Paths are relative to the service's API base and queries are encoded; anything else is refused before a request. Any
2xx answers, anything else throws the library's `TrackerException`s. Simkl's client adds `record` (cached records,
without the token) and `redirect`; its data host is `SimklProvider.publicData`. AniList's is `query(document,
variables)`, answering the `data` object.

### Logging

`TrackerSetup.logger` (and `ServiceChannel`'s) receives the library's lines: services, methods, paths and statuses,
never tokens, codes, bodies, server error text or exception messages. A logger that throws is not called again. The
default, `TrackerLogger.NONE`, logs nothing.

### Evolving types

`TrackerService`, `TrackerCatalog.Kind`, `RatingSource`, `ApiFailureCategory` and `TrackerException` may gain members
in a minor version: a `when` over them needs an `else` branch.
