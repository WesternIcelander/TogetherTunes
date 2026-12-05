# Data model

## Conventions

- **IDs:** UUIDv7, stored as `TEXT` (36 characters) in both dialects. They sort by creation time and need no sequences, so the same code works on SQLite and PostgreSQL. UUIDv7 contains 74 random bits, so item IDs in direct links can't be guessed or enumerated, even though their creation time is visible.
- **Times:** `BIGINT` epoch milliseconds, UTC. No dialect-specific date types.
- **Booleans:** `INTEGER` 0/1. **Enums:** `TEXT`, checked in code.
- **JSON blobs:** `TEXT`, only for data that is never queried (settings, raw metadata).
- **Actors:** anything a user *or* a guest can do (request, vote, add to a queue) records the actor as two nullable columns, `*_user_id` and `*_guest_id`, with a CHECK that exactly one of them is set.
- **Migrations:** numbered SQL files per dialect, `db/migrations/{sqlite,postgres}/NNNN_name.sql`, applied in a transaction and recorded in `schema_migrations`. Keep the two sets equivalent; a test runs both against real databases.
- **SQLite:** `PRAGMA journal_mode=WAL`, `foreign_keys=ON` and `busy_timeout=5000`. Route writes through a single connection, or through a small pool with retry.
- **Data access:** plain JDBC behind small repository classes. A `Dialect` interface covers the few differences (upsert syntax, `RETURNING`, case-insensitive search).

## Tables

### Accounts, roles and auth

```
users(id PK, username UNIQUE, display_name, email NULL, created_at, disabled INTEGER,
      avatar_version BIGINT NULL,   -- profile picture (0043): epoch ms of its last change, NULL = none;
                                    -- the file is <data>/avatars/<id>.jpg (256×256 JPEG made by the server),
                                    -- served as /avatars/<id>.jpg?v=<avatar_version> (api.md#profile-pictures)
      deleted_at BIGINT NULL)       -- 0044: a deleted account's tombstone (auth.md#deleting-an-account), else NULL

password_credentials(user_id PK FK, hash TEXT, updated_at,             -- Argon2id encoded string
      must_change INTEGER)                                           -- 1: temporary password set by an admin

user_identities(id PK, user_id FK, provider_id FK, subject TEXT,
      email NULL, created_at, last_login_at, UNIQUE(provider_id, subject))

oidc_providers(id PK, slug UNIQUE, display_name, issuer, client_id,
      client_secret_enc, scopes, enabled INTEGER, allow_signup INTEGER,
      claim_mapping_json,                                              -- see auth.md#login-providers
      kind TEXT)                                                       -- 'oidc' | 'oauth2', fixed

roles(id PK, name UNIQUE, builtin INTEGER, is_default INTEGER)         -- builtin: 'admin', 'user'
role_permissions(role_id FK, permission TEXT, PRIMARY KEY(role_id, permission))
user_roles(user_id FK, role_id FK, PRIMARY KEY(user_id, role_id))

user_settings(user_id PK FK, settings_json,    -- the user's preferences (ui.md#existing-features-in-the-new-ui): only the keys
      updated_at)                                -- they set ({doubleClickAlone?, webAudio?, debug?}); no row = defaults (api.md /api/me/settings)
      -- also multiOutput (2026-12-05): "Play on several devices at once", set by the WebSocket's sound.multi, not a preference

user_devices(user_id FK, device_id,            -- 0050 (2026-12-05, ui.md "Play on several devices"): the names users give their devices
      name, updated_at, last_seen_at,          -- (PUT /api/me/devices/{deviceId}); device_id: the random id a browser profile / app
      PRIMARY KEY(user_id, device_id))         -- install sends with join. Only named devices have a row (a reset deletes it);
      -- last_seen_at moves at a join (at most once a day); rows unseen for 180 days are swept (retention chore). No IP, no user agent.

invites(id PK, code_hash UNIQUE,             -- auth.md#invites: single-use registration codes; only the code's SHA-256
      created_by_user_id FK NULL, created_at,  -- creator (NULL: account gone); expires_at: 1 h to 30 d after creation
      expires_at, note NULL,                   -- note: who it's for (creator's own text)
      used_by_user_id FK NULL, used_at NULL,   -- set by the registration that used it (same transaction as the account)
      revoked_at NULL)                         -- pending = not used, not revoked, not expired

sessions(id PK, user_id FK, token_hash UNIQUE, kind TEXT,              -- 'cookie' | 'bearer' | 'import'
      created_at, last_seen_at, expires_at, user_agent, ip,
      label NULL, app_client_id NULL)          -- app login (0045): device name; the app's client id (NULL: no app login)
      -- kind 'import' (2026-12-03, auth.md#import-tokens): an import token; label = its name,
      -- expires_at = Long.MAX_VALUE (no expiry), last_seen_at = last use (0: never), ip and user_agent NULL

oauth_codes(id PK, code_hash UNIQUE,        -- app login codes (auth.md#app-login, 0045): SHA-256 of the code only
      user_id FK ON DELETE CASCADE, client_id, -- bound to the user, the client ('togethertunes-app'),
      redirect_uri, code_challenge,         -- the exact redirect and the PKCE S256 challenge
      device_name, created_at, expires_at,  -- valid 60 s; swept 10 min after expiry
      used_at NULL, session_id NULL)        -- single use; session_id: the bearer session its exchange made
                                            -- (a second use revokes it, RFC 6749 §4.1.2)

oauth_device_codes(id PK,                   -- app login device codes (auth.md#app-login "Device code", RFC 8628; 0046)
      device_code_hash UNIQUE,              -- SHA-256 of the device code only
      user_code UNIQUE,                     -- 8 of BCDFGHJKLMNPQRSTVWXZ, stored without the dash
      client_id, device_name,
      created_at, expires_at,               -- valid 10 min; swept 10 min after expiry
      interval_s, last_poll_at NULL,        -- polling interval (grown by slow_down), latest poll
      user_id FK NULL ON DELETE CASCADE,    -- set with decision ('allow' | 'deny') and decided_at by /link
      decision NULL, decided_at NULL,
      used_at NULL, session_id NULL)        -- the one token it gave

guests(id PK, kind TEXT,                    -- 'cookie' | 'ip'
      key_hash TEXT UNIQUE,                 -- SHA-256 of the cookie token, or of the normalised IP key
      ip_last TEXT NULL,                    -- last seen IP (visible to ip.view only)
      display_name, name_chosen INTEGER,    -- 0 = generated adjective+noun
      created_at, last_seen_at, banned INTEGER)

settings(key PK, value_json)                -- server settings, see auth.md
audit_log(id PK, at, actor_user_id NULL, actor_guest_id NULL, ip NULL, action, target, details_json)
```

### Items, libraries, playlists

```
items(id PK, kind TEXT,                     -- 'audio' | 'video'
      title, artist NULL, album NULL, duration_ms,
      source TEXT,                          -- 'upload' | 'youtube'
      youtube_id TEXT NULL UNIQUE,          -- set for youtube; the cache key
      content_sha256 TEXT NULL,             -- of the original upload; dedupe
      content_id TEXT NULL,                 -- 'sha256c8m:<size>:<hex>', chunked SHA-256 of the upload; the pre-check (0012)
      added_by_user_id NULL, added_by_guest_id NULL, added_at,
      status TEXT,                          -- 'pending'|'processing'|'ready'|'failed'|'purged'
      error NULL, loudness_lufs NULL, metadata_json,  -- JSON: {"youtube": {id, uploader?, durationSec?, series?, seasonNumber?, episodeNumber?, track?, artist?}} (yt-dlp's own fields; series..artist since M8, for the classify suggestion) or {"upload": {filename}} (since M8); plus "link": {service, id, videos?} for an item imported from another music service's link (videos: MVFinder's video matches that weren't imported, [{videoId, title?, artists, durationMs?, type}], since 2026-11-22); plus "lookup": {source, id, url, artist, title, matchedBy, namesOnly} once details were looked up online (TrackSplitter's album object, never shown; library-and-ingest.md#looking-details-up-online)
      output_profile TEXT,                  -- encoding its files were made for: profile + video bitrate, e.g. '720p30-3000k-v2'
      original_file TEXT NULL,              -- e.g. 'original.flac', 'original.mkv'; the kept source (every item since 2026-11-10); 'original.audio.mka' = only the audio of a still image
      original_codec TEXT NULL,             -- ffprobe audio codec/container of the original
      original_web INTEGER,                 -- 1 if browsers can play the original (audio uploads only)
      original_gain_db REAL NULL,           -- gain the web client applies to the original (audio uploads only)
      original_cleaned INTEGER NULL,        -- personal data removed from an audio upload's .m4a/.mp3/.flac original (migration 0036, library-and-ingest.md#looking-details-up-online): 1 cleaned, 0 the cleaning failed (never served, original_web 0), NULL not cleaned (other formats; or made before 0036 / without TrackSplitter: the one-time pass cleans those, and an .m4a isn't served meanwhile). Not in media_versions (one original per item)
      cover_bars_checked INTEGER NOT NULL DEFAULT 1, -- whether the item's cover was checked for letterbox bars (migration 0040, library-and-ingest.md#cards): existing rows got 0 and the one-time pass (CoverBarsPass) sets 1; new rows start at 1 (their covers are trimmed when made)
      media_type TEXT,                      -- 'audio'|'uncategorized'|'music_video'|'movie'|'show' (migration 0023, media-types.md); replaced present_as_audio: a video item of type 'audio' plays with its card. Audio items are always 'audio'; new videos 'uncategorized'
      show_name TEXT NULL, season_number INTEGER NULL, episode_number INTEGER NULL,  -- type 'show' only (name and episode required, numbers >= 0); NULL for every other type
      artists_json TEXT NULL,               -- song details (migration 0035, library-and-ingest.md#song-details): JSON array of the track's artists, only with two or more names (artist stays the one string)
      album_artist TEXT NULL, genre TEXT NULL, copyright TEXT NULL, label TEXT NULL,  -- cleaned like the title
      track_no INTEGER NULL, track_total INTEGER NULL, disc_no INTEGER NULL, disc_total INTEGER NULL,  -- whole numbers >= 1 (CHECK); the API takes 1..9999
      isrc TEXT NULL,                       -- 12 letters and digits, upper case
      release_date TEXT NULL,               -- 'YYYY', 'YYYY-MM' or 'YYYY-MM-DD'
      barcode TEXT NULL,                    -- UPC/EAN, 8 to 14 digits. Not in media_versions: details aren't versioned
      last_viewed_at BIGINT NULL,           -- most recent view (media-types.md#views-auto-delete-and-pins)
      pinned_at BIGINT NULL, pinned_by_user_id NULL FK users ON DELETE SET NULL,  -- pinned: never deleted automatically
      encode_preset TEXT NULL,              -- x264 preset its files were made with (NULL: before presets were recorded)
      encode_quality INTEGER,               -- 1: its files are the quality encode (library-and-ingest.md#presets)
      audio_only_ms BIGINT NULL,            -- a video's audio-only file's length (audio-only.m4a from its audio trim, library-and-ingest.md#audio-trim); NULL: none, it is audio.m4a (duration_ms)
      card_version INTEGER,                 -- card format of its card.mp4 (CardEncoder.CARD_VERSION: 1 x264 GOP, 2 skip-frame card, 3 skip-frame card with our own MP4 writer; migration 0018); older ones get a card-only re-encode at startup (library-and-ingest.md#cards)
      card_fonts TEXT NULL,                 -- which fonts drew its card's text: CardFonts.key over title, artist, album (migration 0021); differs from what the current fonts give → card-only re-encode; NULL: from before, made again once (library-and-ingest.md#card-fonts)
      card_text TEXT NULL,                  -- which text its card draws: CardRenderer.textKey (SHA-256 of title, artist, album as drawn; migration 0037); differs from the item's text → card-only re-encode; NULL: from before (library-and-ingest.md#cards)
      loudness_normalized INTEGER,          -- 1: its files' audio has the music loudness normalisation; 0: encoded without it (a movie or show); migration 0024, 1 for everything before. Not matching the media type → audio re-encode (library-and-ingest.md#loudness-and-media-types)
      media_version INTEGER,                -- current version of its files: media/<id>/v<N>/ (0: the flat layout from before versions); only grows (an undo links the old files into a new version), kept by a purge (library-and-ingest.md#storage-layout-and-media-versions)
      last_referenced_at BIGINT,            -- see libraries.md#retention
      purged_at NULL)

media_versions(item_id FK, version INTEGER,  -- PK (item_id, version): what the current and the kept undo version were made with
      published_at BIGINT, kind, duration_ms, output_profile, loudness_lufs, encode_preset, encode_quality,  -- the items publish columns
      audio_only_ms, original_web, original_gain_db,  -- (migration 0015) also restored by an undo
      card_version,                         -- (migration 0018) also restored by an undo
      card_fonts,                           -- (migration 0021) also restored by an undo
      card_text,                            -- (migration 0037) also restored by an undo
      loudness_normalized,                  -- (migration 0024) also restored by an undo
      media_type,                           -- (migration 0023) the item's type when the version was made (a metadata edit of the type updates the current version's row); an undo restores it only when 'audio' is on one side (a still image published as audio ↔ its video), so a classification between video types made meanwhile stays
      edit_json TEXT NULL)                  -- edit settings as JSON: videoStartMs?, videoEndMs?, audioStartMs?, audioEndMs?, originalMs?, firstGopFrames? (the version's first GOP in frames when a smart trim made it shorter than 60; absent = 60) (library-and-ingest.md#trim, #audio-trim)

media_undo(item_id PK FK, version INTEGER,  -- the item's kept previous version, for undo (one step back)
      switched_at BIGINT,                   -- when the item switched away from it; kept for media.undoHours from then
      undoable INTEGER)                     -- 1: that switch was a person's change (edit or undo); 0: a system re-encode (no Undo)

ingest_jobs(id PK, item_id FK, kind TEXT,   -- 'upload' | 'youtube' | 'reencode' | 'refetch' | 'quality' | 'trim'
      state TEXT, attempts, progress REAL, created_at, started_at NULL, finished_at NULL, log TEXT NULL,
      tier TEXT NULL,                       -- preset tier asked for when queued: 'quick' | 'quality' (NULL: decided at start)
      edit_json TEXT NULL)                  -- a 'trim' job's change: parts ("video"/"audio"; absent = video) and their keys (library-and-ingest.md#trim); NULL otherwise

uploads(id PK, user_id NULL, guest_id NULL,  -- exactly one owner
      room_id NULL,                         -- set when the upload is a room request (M3)
      filename, size BIGINT, created_at, updated_at,
      item_id NULL,                         -- set by `complete`; the bytes are then gone
      deduplicated INTEGER)                 -- 1 if `complete` reused an existing item

guest_upload_starts(id PK, guest_id FK,     -- one row per upload a guest started (guests.uploadQuota)
      ip_key_hash NULL,                     -- SHA-256 of the IP key (IPv4 address / IPv6 /64), like guests.key_hash; no IP stored
      created_at)                           -- counted over the last hour; older rows swept with the uploads

library_entries(user_id FK, item_id FK, added_at,
      via TEXT,                             -- 'upload'|'youtube'|'request'|'manual' (entries of the former
                                            -- item sharing became 'manual'; migration 0027 dropped
                                            -- shared_by_user_id and the shares table)
      PRIMARY KEY(user_id, item_id))

playlists(id PK, owner_id FK, name, description NULL, created_at, updated_at,
      builtin TEXT NULL,                    -- 'likes': the user's Liked Songs (at most one per user:
                                            -- UNIQUE(owner_id, builtin)); NULL: an ordinary playlist
      position BIGINT)                      -- the user's own order of their playlists (smallest first;
                                            -- the built-in one is always listed first)
playlist_entries(id PK, playlist_id FK, item_id FK, position REAL, added_at)
-- playlists.import_persistent_id NULL (0041): the Playlist Persistent ID of the library export an imported
-- playlist came from; a re-import of that export refills it (library-and-ingest.md#library-import)
library_imports(id PK, user_id FK users ON DELETE CASCADE, -- library imports (0041): whose library
      started_by_user_id NULL FK users ON DELETE SET NULL,
      source_json,                          -- {"type": "path", "path"} | {"type": "upload", "uploadId"}
      smart_playlists INTEGER,              -- 0/1
      state,                                -- checking | ready | importing | paused | done | failed | cancelled
      counts_json, problems_json,           -- counts; problems (at most 1000)
      playlists_json,                       -- the playlists to make: [{persistentId, name, smart, trackIds}]
      error NULL, created_at, updated_at, started_at NULL, finished_at NULL)
library_import_tracks(import_id FK ON DELETE CASCADE, position, -- PK (import_id, position), the XML's order
      track_id, path NULL, size NULL,       -- the file inside the source (null: missing)
      content_id NULL,                      -- hashed by the check when the size matched a library item
      details_json,                         -- the XML's details, dateAdded, loved, video
      state,                                -- pending | imported | already | skipped | missing
      reason NULL, item_id NULL)            -- no FK: a delete record needn't know about imports

item_links(id PK, item_id FK items,         -- linked media (migration 0038, library-and-ingest.md#linked-media)
      position INTEGER,                     -- the editor's order (0, 1, …)
      kind TEXT,                            -- 'music_video' | 'lyric_video' | 'external' (CHECK)
      target_item_id NULL FK items,         -- the linked item: video kinds only, never item_id itself (CHECK)
      url TEXT NULL, label TEXT NULL,       -- 'external' only (CHECK): http(s) URL; optional label <= 100 chars
      added_by NULL FK users ON DELETE SET NULL, added_at BIGINT)
      -- UNIQUE(item_id, target_item_id), UNIQUE(item_id, url); at most 20 per item (checked by the API).
      -- No ON DELETE on the item references: a delete record of either item removes the rows explicitly.
```

<a id="sync-versions"></a>**Sync versions** (migration `0047_sync_versions`, 2026-11-29; the apps' offline sync, [apps.md](apps.md#offline-sync)):

```
items.sync_version BIGINT DEFAULT 0       -- last change of a column the library/playlist rows show
library_entries.version BIGINT DEFAULT 1  -- added, or added_at/via changed
playlists.version BIGINT DEFAULT 1        -- created; name/description/updated_at; entry added, moved, removed
library_removals(user_id, item_id, version, removed_at,  -- tombstone per removed entry, PK (user_id, item_id);
      ...)                                -- re-adding deletes it; no FKs (may outlive the item); removed_at = DB time
library_sync_floors(user_id PK, version)  -- per user, the newest tombstone version swept
sync_state(id PK CHECK (id = 1), version) -- SQLite's counter (one row); PostgreSQL uses the sequence
                                          -- sync_version_seq and keeps the table only so the schemas match
items / library_entries / playlists / library_removals / library_sync_floors
      .sync_xid BIGINT DEFAULT 0          -- PostgreSQL only (migration 0049_sync_xids): the id of the
                                          -- transaction that set the version (pg_current_xact_id());
                                          -- on floors the newest swept tombstone's; 0 (unused) on SQLite
```

Every version comes from **one server-wide counter**, so versions only grow and never repeat (on PostgreSQL the served versions are keyed by transaction instead, see below). They are set by **triggers** in the same transaction as the change, so every write path is covered (library add/remove, playlists and likes, item edits, ingest status, re-encodes and undo, purge/refetch, classification, guest merge, uploads, library import, account deletion, delete record), including future ones: `items_sync` (an UPDATE of `kind, title, artist, artists_json, album, duration_ms, source, youtube_id, status, media_type, show_name, season_number, episode_number, media_version` that changes a value), `library_entries_sync_insert/update/delete`, `playlists_sync_insert/update`, `playlist_entries_sync_insert/update/delete`. **A new column shown in library or playlist rows must join `items_sync`'s list** (a new migration recreating the trigger in both dialects). An item change is kept on the item row only (no fan-out: no extra rows locked): an entry's version is `max(entry.version, item.sync_version)`, a playlist's served version `max(playlists.version, max sync_version of its items)`, and a user's `libraryVersion` the largest of their entries' (and their items'), tombstones' and floor, at least 1 (about 3 ms on SQLite for a 10 000-item library). The retention sweeper deletes tombstones older than 90 days, raising the user's floor; a purged user's tombstones and floor go with the purge. SQLite serialises writes, so its versions become visible in order and are served as they are. **PostgreSQL** takes numbers from a sequence (no lock held until commit), so a transaction holding version 10 could commit after a sync already saw 11, and a `since=11` would never report it. So there (migration `0049_sync_xids`, 2026-11-29) the same triggers also record the writing transaction in `sync_xid`, and every served version is keyed by `sync_xid + 1` instead of `version` (rows from before 0049 have key 1) and **capped at the reading snapshot's horizon** `pg_snapshot_xmin(pg_current_snapshot())`: every transaction below it has finished, any at or above it may still be running. A `libraryVersion` or playlist version is `min(horizon, largest key)`, so it only grows (transaction ids and horizons only grow), and whatever a read can't see comes from a transaction at or above the horizon, whose key is above the version served: the next `changes` reports it, and a playlist's version moves once it commits. `changes` reads rows with key above `since` and at most the first page's `pg_snapshot_xmax` (later pages stay within what the first could see; the cursor carries it), so while a long transaction runs, syncs re-send what came after it (idempotent upserts). Code: `LibrarySync`, `SyncSql`, `Playlists`. The playlist writes that return a playlist (create, rename, move entries) read it again after commit, since inside their own transaction the version is capped below them. A database restored from a dump starts at lower transaction ids; a stored `since` above the new horizon then answers `full` (sequence values in the `version` columns are still set but no longer read on PostgreSQL).

**An item in a playlist is always in its owner's library** (M9, [libraries.md](libraries.md#playlists)): every `playlist_entries` row has a `library_entries` row for `(playlists.owner_id, item_id)`. Migration `0028_playlists_v2` added the missing ones (`via 'manual'`, `added_at` = when the item first went into one of that user's playlists; uncategorized videos among them stay uncategorized) and numbered each user's playlists 1..n in the order they were listed (most recently changed first).

`purged` items keep their row (title, artist, `youtube_id`), so that history stays readable and a YouTube item can be fetched again. Their files are deleted. Their library and playlist entries are removed `retention.purgedEntryDays` after `purged_at` ([media-types.md](media-types.md#after-media-is-deleted)). Only an admin's **Delete record** removes an item row, together with every row referencing it (the foreign keys to `items` have no `ON DELETE` action, so it deletes them explicitly); `youtube_id` is then free for a new row.

### Rooms

```
rooms(id PK, slug UNIQUE, name, owner_id FK, created_at,
      visibility TEXT,                      -- 'public' | 'unlisted' | 'private'
      control_mode TEXT,                    -- 'owner' | 'vote' | 'open'
      settings_json,                        -- see rooms.md (incl. guest toggles, overlay settings)
      playback_state TEXT,                  -- 'idle' | 'playing' | 'paused' (extensible; see rooms.md)
      current_entry_id NULL, anchor_server_ms, anchor_position_ms,
      version BIGINT,
      current_audio_only INTEGER,           -- 0|1: the current entry plays audio-only (the mode it
                                            -- started with; rooms.md#audio-only-rooms), migration 0016
      alone_user_id NULL FK users UNIQUE,   -- set: this is that user's alone room (rooms.md#alone), 0029
      autoplay_stopped_at BIGINT NULL,      -- autoplay stopped because nobody was there (rooms.md#autoplay,
      autoplay_stopped_reason TEXT NULL,    -- 'nobody'), with the limit that applied; all NULL while it
      autoplay_stopped_minutes INTEGER NULL) -- runs, cleared on resume; migration 0034

alone_sessions(user_id PK FK ON DELETE CASCADE,  -- where a user is (rooms.md#alone), 0029
      room_id NULL FK rooms ON DELETE SET NULL,  -- the room they joined; NULL: alone
      resume_playing INTEGER,               -- 0|1: the alone room played when they joined a room
      deleted_room_name NULL, fork_json NULL, -- a room deleted while they were in it: its name and
                                            -- what a fork copies ({currentItemId, positionMs, playing, queue})
      updated_at)

room_autoplay_selections(                   -- autoplay from playlists (rooms.md#autoplay), 0030
      room_id FK rooms ON DELETE CASCADE,
      playlist_id FK playlists ON DELETE CASCADE,
      user_id FK users ON DELETE CASCADE,   -- the playlist's owner (people select only their own)
      selected_at,
      PRIMARY KEY (room_id, playlist_id))   -- rows of people who lost the right are deleted
                                            -- (AutoplaySelections.prune) in the transaction that took it

play_history(id PK, user_id FK ON DELETE CASCADE, item_id FK ON DELETE CASCADE,  -- 0029
      room_id NULL FK rooms ON DELETE SET NULL,  -- NULL with room_name NULL: played alone
      room_name NULL,                       -- the room's name then (kept once it is deleted)
      played_at,                            -- GET /api/me/history; index (user_id, played_at);
                                            -- trimmed after rooms.requestHistoryDays
      source NULL,                          -- 0048: 'offline' | 'app' for plays an app reported
                                            -- (POST /api/me/plays); NULL: the server's own row
      client_id NULL)                       -- 0048: the app's play id; UNIQUE (user_id, client_id);
                                            -- reported rows kept >= 90 days for idempotency

room_members(room_id FK, user_id FK, role TEXT,   -- 'owner' | 'moderator' | 'member' ('banned' moved to room_bans, 0032)
      joined_at, PRIMARY KEY(room_id, user_id))
room_bans(room_id FK, subject TEXT,          -- 'u:<userId>' | 'g:<guestId>': whom the ban or timeout was for
      target_kind TEXT, target TEXT,          -- 'user' (user id) | 'guest' (guest id) | 'ip' (hash of the IP key)
      expires_at NULL,                        -- NULL = ban until lifted; else a timeout until then
      created_by_user_id NULL, created_at,    -- docs/rooms.md#bans-and-timeouts; replaced room_guest_bans (0032)
      PRIMARY KEY(room_id, subject, target_kind, target))

queue_entries(id PK, room_id FK, item_id FK,
      added_by_user_id NULL, added_by_guest_id NULL, added_at,
      state TEXT,                           -- 'queued'|'suggested'|'playing'|'played'|'skipped'|'removed'
      position REAL, pinned INTEGER, played_at NULL,
      via TEXT NULL,                        -- 'library'|'upload'|'youtube'|'playlist'|'history'|'autoplay' (NULL: older entries)
      added_by_name TEXT NULL,              -- adder's display name at add time (NULL: older entries)
      overlay TEXT NULL,                    -- 'off'|'cards'|'video': the QR overlay decision, recorded once (0020; overlay.md#permissions)
      section TEXT NOT NULL DEFAULT 'manual') -- 'manual'|'autoplay' (0031; rooms.md#autoplay): autoplay entries are
                                            -- added_by_user_id = the person whose selected playlist it came from
-- The room's history is the entries with played_at set and state played/skipped
-- (index (room_id, played_at)); trimmed after rooms.requestHistoryDays. room_requests was
-- dropped in 0011 (its via and by_name copied onto the entries).

votes(entry_id FK, voter_user_id NULL, voter_guest_id NULL, value INTEGER, at,
      UNIQUE(entry_id, voter_user_id), UNIQUE(entry_id, voter_guest_id))
skip_votes(entry_id FK, voter_user_id NULL, voter_guest_id NULL, at, same uniques)

stream_outputs(id PK, room_id FK, kind TEXT,      -- 'rtmp' | 'ts' | 'hls' | 'mp3'
      token TEXT UNIQUE NULL,               -- path token for ts/hls/mp3
      rtmp_url NULL, rtmp_key_enc NULL,     -- rtmp_key_enc: unused since 0007, always NULL
      enabled INTEGER, created_at,
      rtmp_key TEXT NULL,                   -- the RTMP stream key, plain text (0007)
      stopped_reason TEXT NULL,             -- 'idle': the server turned it off (0009)
      stopped_at BIGINT NULL, stopped_idle_minutes INTEGER NULL,
      token_cleartext_at BIGINT NULL)       -- token first used over plain HTTP (0019)
```

`stream_outputs` has a unique index on `(room_id, kind)`: one output of each kind per room (migration 0006). Migration 0007 added `rtmp_key`: RTMP stream keys are stored in plain text (Siggi, 2026-11-10: RTMP sends the key in plain text anyway, and the owner can reveal and copy it). Keys that older versions stored encrypted in `rtmp_key_enc` are decrypted into `rtmp_key` by the server right after the migrations (`output/LegacyRtmpKeys`, every start, a no-op once done), which then sets `rtmp_key_enc` to NULL; a key that can't be decrypted is dropped with a warning naming the output, never the key. The old column stays, unused. Migration 0009 added `stopped_reason`, `stopped_at` and `stopped_idle_minutes`: set when the server's auto turn-off turns an output off (`stopped_reason` `idle`, `no_listeners` (2026-11-10 to 2026-11-15) or, since 2026-12-01, `not_playing`, any kind; [program-output.md](program-output.md#auto-turn-off)), cleared whenever `enabled` changes again. `token` is used only while the room is private; public and unlisted rooms' streams are reached by the room's slug ([program-output.md](program-output.md#stream-urls)); a room that becomes private gets new tokens. The `mp3` kind (2026-11-10) needed no migration: `kind` is free text without a check constraint, and older versions skip rows of kinds they don't know. Migration 0019 added `token_cleartext_at`: when the current token was first presented over plain HTTP ([architecture.md](architecture.md#plain-http)); set only for a private room's valid token, cleared whenever the token is replaced (Rotate, `reissueTokens`).

### Deleted accounts

A deleted account ([auth.md](auth.md#deleting-an-account)) keeps its `users` row as a tombstone (`deleted_at` set, username `deleted:<id>`, display name `Deleted user`, `email` and `avatar_version` NULL, `disabled` 1), so nothing that references it needs `ON DELETE` handling. What each table with a user reference does (`rooms/AccountDeletion`, `Users.tombstone`):

| Table / column | On account deletion |
|---|---|
| `password_credentials`, `user_identities`, `user_roles`, `sessions` (incl. API tokens and app logins), `oauth_codes`, `oauth_device_codes` (decided by them), `user_settings`, `user_devices` | deleted |
| `invites.created_by_user_id` | pending ones revoked (`revoked_at`); the rows stay, crediting "Deleted user" |
| `invites.used_by_user_id` | kept |
| `library_entries`, `playlists` (with Liked Songs) and their `playlist_entries` | deleted; their items get `last_referenced_at` = now (the retention clock starts) |
| `room_autoplay_selections` (own, and of its playlists) | deleted (first, so the rooms' autoplay doesn't pick their songs again) |
| `alone_sessions`, `play_history` | deleted |
| `rooms.owner_id` | the rooms are deleted (the room-delete path); `rooms.alone_user_id`: its alone room is deleted |
| `room_members` | deleted |
| `room_bans` against it (`subject` `u:<id>`, with its IP rows) | deleted; `created_by_user_id` kept |
| `votes`, `skip_votes` | deleted |
| `queue_entries.added_by_user_id` | waiting ones (`queued`/`suggested`) removed (`removed`, like a withdraw); the others kept, `added_by_name` cleared |
| `items.added_by_user_id`, `items.pinned_by_user_id`, `item_links.added_by` | kept |
| `uploads.user_id` | deleted with their part files (a busy one is left to the stale-upload sweep) |
| `library_imports.user_id` / `started_by_user_id` | a running import is cancelled; the rows stay |
| `audit_log` (no foreign keys) | kept, IP included (admins only, `IpAccess`) |

**Purge** ([auth.md](auth.md#purging-a-deleted-user), `auth/UserPurge`, 2026-11-29): the tombstone row itself is deleted. Every foreign key to `users` has a defined purge behaviour:

| Table / column | On purge |
|---|---|
| `items.added_by_user_id`, `items.pinned_by_user_id`, `queue_entries.added_by_user_id`, `item_links.added_by`, `invites.created_by_user_id`, `invites.used_by_user_id`, `room_bans.created_by_user_id`, `library_imports.started_by_user_id` | set to the shared stand-in tombstone `00000000-0000-7000-8000-000000000000` (created on the first purge; not `NULL`: the `items` / `queue_entries` actor-pair CHECK forbids it, and changing it would mean rebuilding both tables on SQLite) |
| `library_imports.user_id` (with its `library_import_tracks`), `uploads.user_id` | deleted |
| `room_bans` against it (`subject` `u:<id>`, or `target_kind` `user` with its id) | deleted (normally gone with the delete) |
| `password_credentials`, `user_identities`, `user_roles`, `sessions`, `user_settings`, `user_devices`, `library_entries`, `playlists`, `room_autoplay_selections`, `alone_sessions`, `play_history`, `room_members`, `votes`, `skip_votes` | already gone with the delete; `ON DELETE CASCADE` |
| `rooms.owner_id`, `rooms.alone_user_id` | none left (deleted with the account); a purge that finds one fails |
| `audit_log` rows relating to it (`actor_user_id`, or the id in `target` or `details_json`) | deleted; one `user.purged` row (target: the id) is written |

No migration: the foreign keys stay as they are. `audit_log` itself is trimmed by `retention.auditDays` (`retention/AuditRetention`).

## Secrets and IP addresses at rest

- `client_secret_enc` is encrypted with AES-GCM (so was `rtmp_key_enc` before migration 0007; RTMP stream keys are now plain text in `rtmp_key`, see above). The key comes from `<data>/secret.key`, generated on first start with permissions 0600, or from an environment variable.
- Session tokens and guest cookie tokens are stored only as SHA-256 hashes.
- Stream URL tokens are stored in plaintext: they have to be shown to the owner again, and they are bearer capabilities that can be rotated.
- IP addresses (`sessions.ip`, `guests.ip_last`, `audit_log.ip`) are stored in plaintext, so that admins with `ip.view` can see them. Repository classes **never** put them in the general-purpose DTOs. They are read only by a separate `IpAccess` service, which checks `ip.view` (see [auth.md](auth.md#ip-address-policy)).
