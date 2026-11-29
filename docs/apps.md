# Apps (desktop and mobile)

**Being built** (Siggi, 2026-11-29): native desktop and mobile apps, in `TTApp/` (a separate project, git-ignored in this repo, with its own Claude session `TTApp`). This document holds the shared design and **what the server provides for them**; the apps' own design lives in their project. Server-side changes the apps need are made here, as PLAN.md steps, never in `TTApp/`; the app session asks for them through Siggi or with `SendMessage` to the `TogetherTunes` session.


**Goal:** native apps for iOS and Android with the same library management and media player features as the web UI (library, playlists, uploads, YouTube import, rooms, room management), plus **offline playback** of playlists the user picks, and joining online rooms without downloading the current item when it is already stored on the device. Started 2026-11-29 (Siggi), together with a **desktop** app.

### Why native

Since 2026-11-10 Safari/WebKit is only best effort for the web client (Siggi's decision after the M3 browser tests): iOS users are meant to use the native app.

The M3 browser tests showed that WebKit (Safari, and every browser on iOS) is the hard platform for synchronised playback: rate changes raise the pitch and stall video, every seek is followed by a ~300 ms hidden clock pause, iOS ignores seeks made before playback starts, and the Web Audio path stutters or goes silent on older devices (iPod touch 7, iOS 15). A WKWebView wrapper would inherit all of that. A native player avoids it:

- **iOS (AVFoundation):** `AVPlayer.setRate(_:time:atHostTime:)` starts at an exact media time at an exact host time, `preroll(atRate:)` and zero-tolerance `seek(to:toleranceBefore:toleranceAfter:)` land exactly, rate nudges keep pitch (`audioTimePitchAlgorithm`), and `AVAudioSession.outputLatency` reports speaker/Bluetooth delay so it can be compensated. Background audio and lock-screen controls come with it.
- **Android (Media3 / ExoPlayer):** exact seeks (`SeekParameters.EXACT`) and pitch-preserving speed changes. Chromium-based browsers on Android already synced flawlessly, so on Android the app is mainly for convenience (background playback, notifications, uploads, offline).

### Sketch

- **Shared logic, native UI** (decided by Siggi with the `TTApp` session, 2026-11-28): one Kotlin Multiplatform module shared by every app (API client, WebSocket/room client, clock sync and sync rules, offline storage, view models); the UI is native per platform so each app looks at home there: **iOS/iPadOS and macOS** SwiftUI + AVPlayer, **Android** Jetpack Compose (Material 3) + Media3/ExoPlayer, **Windows/Linux** Compose Multiplatform Desktop + libmpv. No Chromium, Electron or web views anywhere. Playback is a small native module per platform behind one interface: "play this item at this media position at this server time", plus the same clock sync and sync rules as the web client.
- **Same API.** The apps use the existing JSON API, the WebSocket protocol and the chunked resumable uploads, authenticated with bearer tokens obtained through the browser login below ([auth.md](auth.md#app-login)).
- **Offline playlists.** The user marks playlists as available offline; the app downloads their items (by default `audio.m4a` only: small, the same for every item, and what audio-only mode plays; video per playlist as an option) and keeps the playlist in sync. With no connection, it plays from those copies with no server at all.
- **Rooms from local copies.** In a room, the app needs only the timeline over the WebSocket. If the current (or next) item is stored locally and its file version matches, it plays the local copy in sync instead of streaming it, so joining a room costs almost no data.

### When the app ships

- **Drop the web client's iOS 15 syntax baseline** (Siggi, 2026-11-10): once iOS users have the app, the web UI no longer needs to support iOS 15 Safari. Remove the Safari 15.0 limits from CLAUDE.md (Frontend) and the matching checks in `WebBuildTest`, and raise `web/tsconfig.json`'s target. Remind Siggi of this when the app work starts.
  - **Except the login flow** (Siggi, 2026-11-29: "iOS 15 support should still be maintained at the very least in the login flow"): the app logs in through the system browser, which on an iOS 15 device is Safari 15, so every page the app login can pass through keeps working on Safari 15.0: `/authorize` (consent), `/link` (device code), the login and register views, the password and setup views if reachable, the OIDC/OAuth return pages and anything they load (the shell, router, frame, styles). When the baseline is dropped, keep those on the Safari 15 target: e.g. compile the modules they import with a separate `tsconfig` at the old target, keep them out of anything newer, and keep `WebBuildTest`'s Safari 15 checks for exactly that set of files (listed in the test, so a new import from them is caught).

### Open questions

- May a device keep playing its copy of an item the server has purged (retention) or the user has lost access to?
- Should offline downloading need its own permission or server switch (it amounts to downloading whole playlists), (Guests never download: `guests.download` was removed in M9.)
- Video in offline playlists: per playlist, per item, or never?
- How should the app handle a local copy whose version is outdated: stream the new one at once and replace the copy later on Wi-Fi?

### What the server must keep providing

- **File versions:** every media file served from `/media/{id}/…` should have a stable version a client can compare (a content hash in the item data, and a strong `ETag`), changing whenever the bytes change: a profile re-encode, or a purged YouTube item fetched again into the same row. Clients must be able to tell whether a stored copy is current. An outdated copy still plays in sync (all versions share one timeline), so it can be used until replaced. *(Mostly there since M4: `items.media_version` changes with every encode, including a refetch after a purge (it only grows), and `/media/{id}/v/{N}/…` never changes its bytes. An app can store N with its copy; a content hash could still be added.)*
- **Playlist change tracking:** playlists (and libraries) should be syncable incrementally, e.g. a version per playlist or a "changed since" query, so an app need not refetch a 500-entry playlist to learn that nothing changed.
- **Purging is server-side only:** retention deletes the server's files; nothing may assume no copies exist elsewhere. A purged item keeps its id, so a device copy stays linked to it.
- **Bearer-authenticated WebSockets without `Origin`:** keep accepting an upgrade with no `Origin` header and no cookie, authenticated by the first `{type:"auth"}` message ([auth.md](auth.md)); the Origin check exists to protect cookies, which native apps don't send.
- **Login for apps:** designed in [auth.md](auth.md#app-login) (2026-11-29): authorization code with PKCE in the system browser, plus a device code fallback.
- **Item data for local playback:** whatever the web client needs to play a file correctly (e.g. `originalGainDb`, `presentAsAudio`, durations) must stay in the API, so an app can play its own copy the same way.

### Server answers for the apps (2026-11-29)

- **Bearer auth everywhere:** `/media/**` (with Range) and the chunked uploads (`/api/uploads…`) accept `Authorization: Bearer` (`ActorResolver`: a bearer header decides alone, and bearer requests skip the Origin rule). Items have no HLS; only the program output does (`/live/…`, capability URLs, no auth).
- **Signed media URLs** for players that can't send headers (AVPlayer): planned, see PLAN.md "Signed media URLs".
- **Sign-out:** `POST /api/auth/logout` with the app's own bearer token revokes that token (`204`).
- **Token lifetime:** a bearer token expires after **30 days without use** (sliding; each use moves it, written at most once a minute). The token response carries `expires_in` and `/api/server-info` `appLogin.tokenIdleSeconds`, so an offline app can warn before it has to send the user back to `/authorize`.
- **Guests in the app:** open question for Siggi (joining public rooms as a guest without an account would need a guest token flow without the browser); not in v1 unless Siggi asks.
