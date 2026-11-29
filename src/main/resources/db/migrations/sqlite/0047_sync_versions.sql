-- Offline sync for the apps (docs/apps.md#offline-sync, docs/data-model.md#sync-versions): versions
-- that only grow, so an app can ask what changed in a user's library since the version it holds and
-- revalidate a playlist cheaply. Every version comes from one server-wide counter (here the single
-- row of sync_state; PostgreSQL uses the sequence sync_version_seq and keeps this table only so both
-- schemas match), set by the triggers below in the same transaction as the change, so every write
-- path is covered.
--   items.sync_version: the last change of a column the library and playlist rows show (kind,
--     title, artist(s), album, duration, source, YouTube id, status (incl. purged), media type and
--     show details, media_version (which also names the cover)). 0 = not changed since this
--     migration. Kept on the item row itself (no fan-out to every library holding the item).
--   library_entries.version: when the entry was added (or its added_at/via changed).
--   library_removals: a tombstone per removed entry (user, item) with the version of the removal;
--     re-adding deletes it. removed_at (database time) lets old tombstones be swept (90 days);
--     library_sync_floors then keeps, per user, the newest version swept, and a "changes since" older
--     than that answers full: true. No foreign keys: a tombstone may outlive its item row (delete
--     record) and is swept with the rest.
--   playlists.version: creation, a change of name/description/updated_at, an entry added, removed
--     or moved. A playlist's version as served is the larger of it and its items' sync_version.
-- A user's libraryVersion is the largest of their entries' and entries' items' versions, their
-- tombstones' and their floor (at least 1). Existing rows start at version 1.
CREATE TABLE sync_state (
    id      INTEGER NOT NULL PRIMARY KEY CHECK (id = 1),
    version BIGINT  NOT NULL
);
INSERT INTO sync_state (id, version) VALUES (1, 1);

ALTER TABLE items ADD COLUMN sync_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_entries ADD COLUMN version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE playlists ADD COLUMN version BIGINT NOT NULL DEFAULT 1;
CREATE INDEX library_entries_user_id_version ON library_entries (user_id, version);

CREATE TABLE library_removals (
    user_id    TEXT   NOT NULL,
    item_id    TEXT   NOT NULL,
    version    BIGINT NOT NULL,
    removed_at BIGINT NOT NULL,
    PRIMARY KEY (user_id, item_id)
);
CREATE INDEX library_removals_user_id_version ON library_removals (user_id, version);
CREATE INDEX library_removals_removed_at ON library_removals (removed_at);

CREATE TABLE library_sync_floors (
    user_id TEXT   NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL
);

CREATE TRIGGER items_sync AFTER UPDATE OF kind, title, artist, artists_json, album, duration_ms, source,
    youtube_id, status, media_type, show_name, season_number, episode_number, media_version ON items
WHEN OLD.kind IS NOT NEW.kind OR OLD.title IS NOT NEW.title OR OLD.artist IS NOT NEW.artist
    OR OLD.artists_json IS NOT NEW.artists_json OR OLD.album IS NOT NEW.album
    OR OLD.duration_ms IS NOT NEW.duration_ms OR OLD.source IS NOT NEW.source
    OR OLD.youtube_id IS NOT NEW.youtube_id OR OLD.status IS NOT NEW.status
    OR OLD.media_type IS NOT NEW.media_type OR OLD.show_name IS NOT NEW.show_name
    OR OLD.season_number IS NOT NEW.season_number OR OLD.episode_number IS NOT NEW.episode_number
    OR OLD.media_version IS NOT NEW.media_version
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE items SET sync_version = (SELECT version FROM sync_state WHERE id = 1) WHERE id = NEW.id;
END;

CREATE TRIGGER library_entries_sync_insert AFTER INSERT ON library_entries
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE library_entries SET version = (SELECT version FROM sync_state WHERE id = 1)
        WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
    DELETE FROM library_removals WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
END;

CREATE TRIGGER library_entries_sync_update AFTER UPDATE OF added_at, via ON library_entries
WHEN OLD.added_at IS NOT NEW.added_at OR OLD.via IS NOT NEW.via
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE library_entries SET version = (SELECT version FROM sync_state WHERE id = 1)
        WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
END;

CREATE TRIGGER library_entries_sync_delete AFTER DELETE ON library_entries
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    INSERT INTO library_removals (user_id, item_id, version, removed_at)
        VALUES (OLD.user_id, OLD.item_id, (SELECT version FROM sync_state WHERE id = 1),
                CAST((julianday('now') - 2440587.5) * 86400000.0 AS INTEGER))
        ON CONFLICT (user_id, item_id) DO UPDATE SET version = excluded.version, removed_at = excluded.removed_at;
END;

CREATE TRIGGER playlists_sync_insert AFTER INSERT ON playlists
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE playlists SET version = (SELECT version FROM sync_state WHERE id = 1) WHERE id = NEW.id;
END;

CREATE TRIGGER playlists_sync_update AFTER UPDATE OF name, description, updated_at ON playlists
WHEN OLD.name IS NOT NEW.name OR OLD.description IS NOT NEW.description OR OLD.updated_at IS NOT NEW.updated_at
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE playlists SET version = (SELECT version FROM sync_state WHERE id = 1) WHERE id = NEW.id;
END;

CREATE TRIGGER playlist_entries_sync_insert AFTER INSERT ON playlist_entries
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE playlists SET version = (SELECT version FROM sync_state WHERE id = 1) WHERE id = NEW.playlist_id;
END;

CREATE TRIGGER playlist_entries_sync_update AFTER UPDATE OF playlist_id, item_id, position ON playlist_entries
WHEN OLD.playlist_id IS NOT NEW.playlist_id OR OLD.item_id IS NOT NEW.item_id OR OLD.position IS NOT NEW.position
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE playlists SET version = (SELECT version FROM sync_state WHERE id = 1)
        WHERE id = NEW.playlist_id OR id = OLD.playlist_id;
END;

CREATE TRIGGER playlist_entries_sync_delete AFTER DELETE ON playlist_entries
BEGIN
    UPDATE sync_state SET version = version + 1 WHERE id = 1;
    UPDATE playlists SET version = (SELECT version FROM sync_state WHERE id = 1) WHERE id = OLD.playlist_id;
END;
