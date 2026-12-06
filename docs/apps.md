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

### Decisions (2026-11-29)

- **Signed-in only:** no guests and no anonymous use in the app (see "Server answers" below).
- **Offline use is in** (Siggi, via the `TTApp` session):
  - Playlists can be made available offline.
  - The app plays in **alone mode** with no connection to the server.
  - It **caches** what plays and **pre-caches** upcoming queue entries.
  - Media is kept in two stores on the device: **pinned** (offline items) and a **purgeable cache** the OS may clear.
  - **Signing out deletes** that account's downloaded media.
- **Alone mode is local to each device** (Siggi, 2026-11-29): the app never uses the user's server-side alone room or play session (`/api/me/play-session*`) for its own state. The current song, queue, history, autoplay (run in the app by the server's autoplay rules) and the playlists picked for autoplay live on the device; media streams or plays from local copies; plays are reported to the server (`POST /api/me/plays`, `source: "app"` online, `"offline"` offline) for history and play counts.
- **Rooms in the app** use only the room socket: `join {room, mode, windowId?}` and `leave` (or closing the socket). That never touches the play session, so the user's web tabs and other devices stay where they are (alone or in another room); permissions, bans and presence don't depend on the play session. Fork/restore on leaving is the app's own business. While the app's socket is in a room in `listen` or `remote` mode, the **server records the user's plays there** (`play_history`), so the app must not report those again. **Sound:** a `join` with a `windowId` makes the app one of the person's windows for "one window with sound per person" (`sound`, `sound.claim`, `sound.released`): claiming the sound in the app then silences the user's web windows and vice versa. While another window or device holds the sound, the app can mute or unmute it with `sound.mute` (e.g. its system media controls' Play / Pause when the person may not pause the room), and learns the holder's mute from `sound {holder: false, muted}`; when the app holds the sound it applies a received `sound.mute` as its own listener mute and reports its mute with `sound.muted` after each `sound {holder: true}` and on every change ([api.md](api.md#websocket), since 2026-12-01); without a `windowId` the app takes no part and web windows aren't affected. **Play on several devices** (2026-12-05, [api.md](api.md#websocket), [ui.md](ui.md#alone-and-in-rooms)): the app's `join` also sends `deviceId` (a random id created once and kept for the install, same syntax as `windowId`), `deviceKind` (`ios`, `android` or `desktop`) and `deviceName` (the OS's device name, e.g. "Siggi's iPhone"; the server cleans it and cuts it to 40 characters; a name the user gave the device in Settings, `PUT /api/me/devices/{deviceId}`, wins over it). The app then gets `devices` (the person's devices as this window sees them: `name`, `kind`, `active`, `thisDevice`, `thisWindow`, the other device's `room`, `multiOutput`) after its `sound` and on every change, and can show the devices list (button right of the media controls in Now Playing): `sound.activate {deviceId}` / `sound.deactivate {deviceId}` / `sound.multi {enabled}`, and `sound.focus` when the app comes to the foreground. A device with `multiOutput` on gets `sound {holder: true}` / `sound.released` exactly as before, so the player logic doesn't change; remote mute goes to every playing device, and the non-holder's `muted` is the combination. Platform playback targets (AirPlay on iOS) are the app's own, under the checkbox. While the app plays alone locally it has no socket, so the web doesn't know about it.
- **Server work this needs** (shapes from the `TTApp` session; Siggi wants them built ahead of the app's offline milestone): incremental library/playlist sync (**built 2026-11-29**, see [Offline sync](#offline-sync)), and **reporting plays made offline** with the time they happened (**built 2026-11-29**, see [Offline plays](#offline-plays)).

### When the app ships

- **Drop the web client's iOS 15 syntax baseline** (Siggi, 2026-11-10): once iOS users have the app, the web UI no longer needs to support iOS 15 Safari. Remove the Safari 15.0 limits from CLAUDE.md (Frontend) and the matching checks in `WebBuildTest`, and raise `web/tsconfig.json`'s target. Remind Siggi of this when the app work starts.
  - **Except the login flow** (Siggi, 2026-11-29: "iOS 15 support should still be maintained at the very least in the login flow"): the app logs in through the system browser, which on an iOS 15 device is Safari 15, so every page the app login can pass through keeps working on Safari 15.0: `/authorize` (consent), `/link` (device code), the login and register pages, the password and setup pages if reachable, and the OIDC/OAuth return page (`/auth/popup-done`).
  - **Already separate** (Siggi, 2026-12-02: the iOS 15 baseline stays for now, but the login flow left the single-page app): those pages are standalone documents with their own TypeScript project, `web/tsconfig.login.json` (standalone, target ES2022 / lib ES2021), compiled into `/js/login/` ([ui.md](ui.md#login-pages)). `WebBuildTest` checks `/js/login/` against the Safari 15.0 baseline on its own and that it imports no app module. So dropping the baseline means: raise `web/tsconfig.json` only, restrict `WebBuildTest`'s general Safari 15 checks (`compiledJavaScriptStaysWithinBrowserBaseline`) to everything outside `/js/login/` and keep `loginPagesAreTheirOwnProjectAtTheSafari15Baseline`; the login pages still share `main.css`, so the CSS check stays for whatever they use (or they get a stylesheet of their own then).

### Import tokens

(2026-12-03, [auth.md](auth.md#import-tokens).) Links reach a user's library from an iPhone through a share-sheet automation (an iOS Shortcut) that POSTs to `POST /api/imports/youtube` with an **import token**, because App Review guideline 5.2.3 rules out fetching from YouTube in the iOS app. **The iOS app must not link to, mention or explain this** (no button, no help text, no link to the user guide or the Settings section). Nothing in the app's API changes: import tokens are a separate kind of token (`sessions.kind = 'import'`), refused (`403 token_not_allowed`) everywhere but that one route, and never listed in `GET /api/me/sessions`. The `/api/imports/youtube` answer gained `title`, and the request an optional `classifyLater` (additive). *Tell the `TTApp` session.*

### Open questions

- May a device keep playing its copy of an item the server has purged (retention) or the user has lost access to?
- Should offline downloading need its own permission or server switch (it amounts to downloading whole playlists), (Guests never download: `guests.download` was removed in M9.)
- Video in offline playlists: per playlist, per item, or never?
- How should the app handle a local copy whose version is outdated: stream the new one at once and replace the copy later on Wi-Fi?

### What the server must keep providing

- **File versions:** every media file served from `/media/{id}/…` should have a stable version a client can compare (a content hash in the item data, and a strong `ETag`), changing whenever the bytes change: a profile re-encode, or a purged YouTube item fetched again into the same row. Clients must be able to tell whether a stored copy is current. An outdated copy still plays in sync (all versions share one timeline), so it can be used until replaced. *(Mostly there since M4: `items.media_version` changes with every encode, including a refetch after a purge (it only grows), and `/media/{id}/v/{N}/…` never changes its bytes. An app can store N with its copy; a content hash could still be added.)*
- **Playlist change tracking:** playlists (and libraries) should be syncable incrementally, so an app need not refetch a 500-entry playlist to learn that nothing changed. *(Built 2026-11-29: [Offline sync](#offline-sync).)*
- **Purging is server-side only:** retention deletes the server's files; nothing may assume no copies exist elsewhere. A purged item keeps its id, so a device copy stays linked to it.
- **Bearer-authenticated WebSockets without `Origin`:** keep accepting an upgrade with no `Origin` header and no cookie, authenticated by the first `{type:"auth"}` message ([auth.md](auth.md)); the Origin check exists to protect cookies, which native apps don't send.
- **Login for apps:** designed in [auth.md](auth.md#app-login) (2026-11-29): authorization code with PKCE in the system browser (built, see [Logging in](#logging-in)), plus a device code fallback (built, same section).
- **Planned next entry** (2026-12-06, [rooms.md](rooms.md#planned-next)): the room state's `timeline.next: {entryId, startsAtServerMs, committed}` names the entry that plays next and when (committed 5 s before the end). The apps can hand it to the system player ahead of time (e.g. a queued player item), so it starts on time in the background without waiting for the server's message; the server's advance anchors it at exactly `startsAtServerMs`. If a later state names another entry or anchor, follow that like a skip.
- **Item data for local playback:** whatever the web client needs to play a file correctly (e.g. `originalGainDb`, `presentAsAudio`, durations) must stay in the API, so an app can play its own copy the same way.

### Logging in

Built 2026-11-29 ([auth.md](auth.md#app-login), routes in [api.md](api.md#app-login)): authorization code with PKCE (RFC 7636, S256 only) in the system browser. The device code fallback (RFC 8628) is at the end of this section.

1. **Check the server:** `GET {url}/api/server-info` (no auth):
   ```json
   {"name": "TogetherTunes", "version": "1.0-SNAPSHOT", "apiVersion": 1,
    "publicBaseUrl": "https://tunes.example", "iconUrl": "https://tunes.example/img/logo128.png",
    "appLogin": {"authorize": "https://tunes.example/authorize", "token": "https://tunes.example/api/oauth/token",
                 "deviceAuthorization": "https://tunes.example/api/oauth/device",
                 "scheme": "togethertunes", "tokenIdleSeconds": 2592000}}
   ```
   Use `publicBaseUrl` from here on if it differs from what the user typed.
2. **Make a PKCE pair and a state:** `code_verifier` = 43–128 characters of `[A-Za-z0-9-._~]` (e.g. 32 random bytes, base64url without padding); `code_challenge` = base64url(SHA-256(verifier)) without padding; `state` = random, up to 512 printable ASCII characters.
3. **Open the browser** (system browser: `ASWebAuthenticationSession` with callback scheme `togethertunes`, Custom Tabs, or the default browser with a loopback listener):
   ```
   https://tunes.example/authorize?response_type=code&client_id=togethertunes-app
     &redirect_uri=http%3A%2F%2F127.0.0.1%3A53682%2Fcallback
     &code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256
     &state=af0ifjsldkj&device_name=Siggi%27s%20MacBook
   ```
   Allowed `redirect_uri` values, exactly: `http://127.0.0.1:{port}/callback`, `http://[::1]:{port}/callback` (desktop: listen on that port for one request), `togethertunes://auth/callback` (mobile). `localhost`, other paths, queries or fragments are refused with an error page (never a redirect). `device_name` (1–64 characters, optional; default "TogetherTunes app") is what Settings → Sessions shows ("App: Siggi's MacBook").
4. **The browser comes back** to the redirect: `…/callback?code=<43 characters>&state=af0ifjsldkj` after Allow, or `…/callback?error=access_denied&state=af0ifjsldkj` after Deny. Check `state`. The code is valid for **60 s** and works **once**.
5. **Exchange the code** (no cookies, no Origin needed):
   ```
   POST https://tunes.example/api/oauth/token
   Content-Type: application/x-www-form-urlencoded

   grant_type=authorization_code&code=<code>&redirect_uri=http%3A%2F%2F127.0.0.1%3A53682%2Fcallback
     &client_id=togethertunes-app&code_verifier=dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk
   ```
   (JSON with the same fields works too.) → `200`, `Cache-Control: no-store`:
   ```json
   {"access_token": "<43 characters>", "token_type": "Bearer", "expires_in": 2592000,
    "user": {"kind": "user", "id": "…", "username": "siggi", "displayName": "Siggi", "roles": ["admin"],
             "mustChangePassword": false, "name": "Siggi", "isGuest": false, "hasPassword": true,
             "avatarUrl": "/avatars/….jpg?v=…", "permissions": ["…"]}}
   ```
   `user` is exactly `GET /api/me`. Errors: `{"error": "invalid_grant", "error_description": "…"}` (`400 invalid_request`, `400 invalid_grant`, `400 unsupported_grant_type`, `401 invalid_client`). Using a code twice fails and revokes the token the first use gave, so never retry a successful exchange.
6. **Use the token:** `Authorization: Bearer <access_token>` on the API and `/media/**`; on the WebSocket send `{"type": "auth", "token": "<access_token>"}` first. It expires after `expires_in` seconds **without use** (sliding; each use extends it). A `401` means it was revoked or expired: start again at step 2.
7. **Sign out:** `POST /api/auth/logout` with the token → `204`; it revokes exactly that token.

**Device code** (for devices where the system browser is awkward: a headset, a TV, a desktop app over SSH, a phone whose browser isn't signed in). Steps 1, 6 and 7 are the same.

1. **Ask for a code** (no cookies, no Origin; JSON works too):
   ```
   POST https://tunes.example/api/oauth/device
   Content-Type: application/x-www-form-urlencoded

   client_id=togethertunes-app&device_name=Living%20room%20TV
   ```
   → `200`, `Cache-Control: no-store`:
   ```json
   {"device_code": "<43 characters>", "user_code": "BCDF-GHJK",
    "verification_uri": "https://tunes.example/link",
    "verification_uri_complete": "https://tunes.example/link?code=BCDF-GHJK",
    "expires_in": 600, "interval": 5}
   ```
   Keep `device_code` secret. Errors as the token endpoint's (`401 invalid_client`, `400 invalid_request`).
2. **Show** the user code and `verification_uri` (and/or a QR code of `verification_uri_complete`): "On any device, open tunes.example/link and enter BCDF-GHJK". The user signs in there if needed, enters the code (case and dashes don't matter), checks that the code matches and taps **Allow**.
3. **Poll** every `interval` seconds (wait before the first poll too):
   ```
   POST https://tunes.example/api/oauth/token
   Content-Type: application/x-www-form-urlencoded

   grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code&device_code=<device_code>&client_id=togethertunes-app
   ```
   - `400 {"error": "authorization_pending"}`: not yet; keep polling.
   - `400 {"error": "slow_down"}`: polled too soon; add 5 s to the interval for this and every later poll.
   - `400 {"error": "access_denied"}`: the user tapped Deny; stop.
   - `400 {"error": "expired_token"}`: the 10 minutes are over; start again at 1.
   - `400 {"error": "invalid_grant"}`: the code is unknown or used already, or the account is disabled; start again.
   - `200`: the same token response as step 5 above (`access_token`, `token_type`, `expires_in`, `user`). A device code gives one token only.

### Server answers for the apps (2026-11-29)

- **Bearer auth everywhere:** `/media/**` (with Range) and the chunked uploads (`/api/uploads…`) accept `Authorization: Bearer` (`ActorResolver`: a bearer header decides alone, and bearer requests skip the Origin rule). Items have no HLS; only the program output does (`/live/…`, capability URLs, no auth).
- **Signed media URLs** for players that can't send headers (AVPlayer): in (2026-11-29), see [Signed media URLs](#signed-media-urls).
- **Sign-out:** `POST /api/auth/logout` with the app's own bearer token revokes that token (`204`).
- **Token lifetime:** a bearer token expires after **30 days without use** (sliding; each use moves it, written at most once a minute). The token response carries `expires_in` and `/api/server-info` `appLogin.tokenIdleSeconds`, so an offline app can warn before it has to send the user back to `/authorize`.
- **Accent colour, heart colours and logo** (Siggi, 2026-11-30: the apps use them too): the `accent`, `heartLiked`, `heartUnliked` and `logo` preferences of `GET /api/me/settings` (bearer works). The apps compute the colours exactly as the web page does: the algorithm and constants are in [api.md](api.md#user-preference-colours). The flat logo is `/img/logo-flat.svg` (or a copy bundled with the app) tinted with the accent.
- **Guests in the app:** **no** (Siggi, 2026-11-29): the app can't be used signed out, so there are no guests and no anonymous use in the app; joining a room in the app needs an account. (The web keeps its guests.)

### Offline sync

Built 2026-11-29 (routes in [api.md](api.md), storage in [data-model.md](data-model.md#sync-versions)). The app keeps a local copy of the user's library and of every playlist and refreshes it cheaply.

- **Versions** are opaque integers that only grow (a reset or restore never repeats one for the same library or playlist). Store them as 64-bit integers and compare for equality only; don't do arithmetic on them or compare them across playlists, and don't expect them to be dense or to differ between playlists. A version may move without a visible change (then a sync or fetch returns nothing new, or the same rows again).
  - **`libraryVersion`** (in `GET /api/me`, and in every `changes` answer): moves when an item is added to or removed from the user's library, when an entry's `addedAt`/`via` changes (library import), and when an item in it changes in a way its row shows: title, artist(s), album, `durationMs`, `kind`, `mediaType` and show details, `status` (also `purged`, and back to `pending` when a purged YouTube item is fetched again), `presentAsAudio`, **`mediaVersion`** (every re-encode or undo; it also names the cover, `/media/{id}/v/{N}/cover.jpg`). Every library entry's `item` now carries `mediaVersion`, so the app knows from the sync alone that its stored copy is outdated.
  - **A playlist's `version`** (in every playlist object, Liked Songs included): moves on rename or description change, an entry added, removed or moved, and when one of its items changes as above. Reordering the user's playlists (`PUT /api/playlists/order`) moves no playlist's version (the list's ETag changes).
  - **Playlist edits** (2026-12-01): `GET /api/playlists/{id}` and `GET /api/me/likes` also carry the playlist's order `hash`, and the add / move / remove / like / unlike endpoints take an optional `expectHash`, answering `{hash, match, entryIds?}` or, on no match, the whole playlist ([api.md](api.md#playlist-order-hash)); the web UI uses it to show edits at once. Optional: without `expectHash` the endpoints answer as before, so the apps can switch when it suits them (an app editing offline could use it to notice that the playlist changed elsewhere).
- **Library:** `GET /api/library/changes?since=<libraryVersion>[&cursor=&limit=]` → `{libraryVersion, full: false, upserted: [entry], removed: [itemId], nextCursor?}`. `upserted` entries are exactly `GET /api/library`'s (same code), oldest change first, every media type; `removed` (first page only) lists items that left the library (re-added items come as upserts, not removals). Page with `nextCursor` (`limit` 1–1000, default 200, same `since`); `libraryVersion` is the same on every page (the version the first page was computed at), so **store it only after the last page**. Something that changes while you page comes in the next sync. **`{libraryVersion, full: true}`** means the server can't answer from `since` (below 1, newer than the server's, or older than the removal tombstones it keeps, 90 days): refetch the whole library with `GET /api/library` (paged) and then store the `libraryVersion` of the `full` answer (read **before** the refetch, so nothing that changes during it is skipped; the first app sync uses the same: `since=0` → `full`, refetch, store).
- **Playlists:** `GET /api/playlists` sends `ETag` (over the whole page: ids, order, names, versions, …) and `GET /api/playlists/{id}` and `GET /api/me/likes` send `ETag: "p<version>"`, all with `Cache-Control: no-cache, private`; send the stored tag in `If-None-Match` and get `304` (empty body) when nothing changed. A `304` on `GET /api/playlists/{id}` costs the server one row read. Compare each listed playlist's `version` with the stored one and fetch only those that differ (with `If-None-Match` anyway); a playlist missing from the list was deleted.
- **Upserts are idempotent; a sync may re-send rows.** A sync may send an entry the app already has, unchanged (on a PostgreSQL server, while some other write is still in flight, `changes` stops its `libraryVersion` below it and sends again what came after; 2026-11-29). Apply every upsert as "replace this entry"; a removal of an item the app doesn't have is a no-op. Nothing committed late is ever missed, so no periodic full refetch is needed.

Example: refreshing after the app was offline.

```
GET https://tunes.example/api/me                      → {..., "libraryVersion": 48211}
(stored: 48170, so the library changed)
GET https://tunes.example/api/library/changes?since=48170
Authorization: Bearer <token>
```
→
```json
{"libraryVersion": 48211, "full": false,
 "upserted": [{"item": {"id": "0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b", "kind": "audio", "title": "Song",
               "artist": "Artist", "durationMs": 215000, "source": "upload", "status": "ready",
               "presentAsAudio": false, "mediaType": "audio", "mediaVersion": 3},
               "addedAt": 1795300000000, "via": "upload"}],
 "removed": ["0193a0ff-1111-7222-8333-444455556666"]}
```
(no `nextCursor`: last page; store 48211.) Then the playlists:

```
GET https://tunes.example/api/playlists
If-None-Match: "l3f9c2e1d0a7b6c5d4e3f2a1b0c9d8e7f"    → 200 (something changed) with the new ETag
GET https://tunes.example/api/playlists/0193b000-aaaa-7bbb-8ccc-dddddddddddd
If-None-Match: "p48190"                               → 200 with ETag "p48205" (it changed)
GET https://tunes.example/api/playlists/0193b000-eeee-7fff-8000-111111111111
If-None-Match: "p47002"                               → 304
```

### Offline plays

Built 2026-11-29 (`POST /api/me/plays`, [api.md](api.md)). The app reports the plays it made itself so the user's history (`GET /api/me/history`) and the items' views stay right: `source: "offline"` for plays with no connection (queue them, send when back online), `source: "app"` for plays in the app's local alone mode while online (send each right after the song, or batch them). **Never report plays in rooms**: the server already records them for everyone present.

- Each play has the app's own **UUIDv7 `id`**: the server keeps it per user, so a resend (a timeout, a retry after a crash) is ignored. Keep a queued play until a `200` came back for its batch; drop it then, accepted or ignored.
- `playedAt` (epoch ms, when it started), `playedMs` (how long it played, ≥ 0; recorded but not used for a rule: any play counts, as on the server, where every start is a history row and a view).
- **Ignored, not errors** (`{accepted, ignored}` counts them): unknown items (deleted since), `playedAt` more than 5 min in the future or older than 90 days, an id already reported. So a `200` always clears the queue.
- `400 invalid_plays` rejects the whole batch (malformed: an `id` that isn't a UUIDv7, a non-integer time, negative `playedMs`, a `source` other than `offline`/`app`); fix or drop the offending play. Unknown fields inside a play are ignored. At most **500 plays** per request (`413 too_many_plays`): send a bigger queue in several batches.
- Accepted plays show in the history at their `playedAt`, in time order with the rest, with their `source` (the server's own rows say `room` or `alone`), and count as views of the item (`last_viewed_at` only moves forward; this is what the auto-delete timers of movies and shows read). They don't feed the server alone room's recently-played weighting (it counts songs started in that room, and the app's alone mode is local anyway).

Example: back online with two queued plays.

```
POST https://tunes.example/api/me/plays
Authorization: Bearer <token>
Content-Type: application/json

{"plays": [
  {"id": "0193c000-1111-7222-8333-444455556666", "itemId": "0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b",
   "playedAt": 1795300000000, "playedMs": 215000, "source": "offline"},
  {"id": "0193c000-1111-7222-8333-444455556667", "itemId": "0193a0ff-1111-7222-8333-444455556666",
   "playedAt": 1795300215000, "playedMs": 41000, "source": "offline"}]}
```
→ `200 {"accepted": 1, "ignored": 1}` (the second item was deleted meanwhile). Sending the same batch again → `{"accepted": 0, "ignored": 2}`.

### Signed media URLs

For a player that can't send an `Authorization` header (AVPlayer), the app asks the server for URLs that carry their own short-lived credential ([api.md](api.md), `POST /api/items/{id}/media-urls`):

```
POST https://tunes.example/api/items/0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/media-urls
Authorization: Bearer <token>
Content-Type: application/json

{"ttlSeconds": 21600}
```
→
```json
{"expiresAt": 1795392000000, "mediaVersion": 2,
 "files": {"audio.m4a": "/media/0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/v/2/audio.m4a?sig=AQAAAZ…",
           "mezz.mp4": "/media/0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/v/2/mezz.mp4?sig=AQAAAZ…",
           "cover.jpg": "/media/0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/v/2/cover.jpg?sig=AQAAAZ…",
           "cover-thumb.jpg": "/media/0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/v/2/cover-thumb.jpg?sig=AQAAAZ…"}}
```

- **Fetch once per item play**, prefix the URLs with the server's base URL and hand them to the player as they are (no headers; Range works as usual). The body is optional (default 6 h, 60 s to 24 h).
- **Refresh before `expiresAt`** (e.g. when less than 10 minutes are left and the player may still need bytes, or when a play resumes much later): fetch again and swap the URL. A URL also stops working when the app's token is revoked (sign-out) or expires, or the account is disabled or deleted; any refusal is a plain `403`, so on a `403` fetch new URLs once, and if that fails too, treat it like a `401` on the API.
- The URLs are versioned: a re-encode doesn't change the bytes behind them, and they keep working while that version exists. They name the version current when they were issued (`mediaVersion`).
- `sig` is a credential: don't log it or put it in crash reports.
- **Cover thumbnails** (2026-12-05, [library-and-ingest.md](library-and-ingest.md#cover-thumbnails)): every cover has a small `cover-thumb.jpg` beside it (at most 200 px on its longest side). Use it wherever a cover is shown small (library, playlist and search rows, the queue, history, the mini player) and keep `cover.jpg` for Now Playing, the item page and the system media controls: the room state and linked items carry `coverThumbUrl` next to every `coverUrl`, and a library row's thumbnail is `/media/{id}/v/{mediaVersion}/cover-thumb.jpg` (cache it like the cover: versioned URLs never change). Like the cover it is open to anyone, so it needs no signed URL.
- **Downloads for offline** keep using `Authorization: Bearer` on the plain `/media/…` URLs (URLSession can send headers); signed URLs are for streaming playback only.
