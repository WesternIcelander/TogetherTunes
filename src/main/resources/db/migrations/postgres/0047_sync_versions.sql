-- Offline sync for the apps (docs/apps.md#offline-sync, docs/data-model.md#sync-versions): versions
-- that only grow, so an app can ask what changed in a user's library since the version it holds and
-- revalidate a playlist cheaply. Every version comes from one server-wide counter: the sequence
-- sync_version_seq (no row lock held until commit, so concurrent writers never wait on each other
-- for it). The sync_state table exists only so the schema matches SQLite's, where its single row
-- is the counter. The triggers below set the versions in the same transaction as the change, so
-- every write path is covered.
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
CREATE SEQUENCE sync_version_seq START WITH 2;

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

-- items, library_entries (added_at/via) and playlists (name/description/updated_at): the row's
-- own version, set before the update.
CREATE FUNCTION sync_items() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.sync_version := nextval('sync_version_seq');
    RETURN NEW;
END
$$;

CREATE FUNCTION sync_row_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.version := nextval('sync_version_seq');
    RETURN NEW;
END
$$;

CREATE TRIGGER items_sync BEFORE UPDATE OF kind, title, artist, artists_json, album, duration_ms, source,
    youtube_id, status, media_type, show_name, season_number, episode_number, media_version ON items
FOR EACH ROW
WHEN (OLD.kind IS DISTINCT FROM NEW.kind OR OLD.title IS DISTINCT FROM NEW.title
    OR OLD.artist IS DISTINCT FROM NEW.artist OR OLD.artists_json IS DISTINCT FROM NEW.artists_json
    OR OLD.album IS DISTINCT FROM NEW.album OR OLD.duration_ms IS DISTINCT FROM NEW.duration_ms
    OR OLD.source IS DISTINCT FROM NEW.source OR OLD.youtube_id IS DISTINCT FROM NEW.youtube_id
    OR OLD.status IS DISTINCT FROM NEW.status OR OLD.media_type IS DISTINCT FROM NEW.media_type
    OR OLD.show_name IS DISTINCT FROM NEW.show_name OR OLD.season_number IS DISTINCT FROM NEW.season_number
    OR OLD.episode_number IS DISTINCT FROM NEW.episode_number
    OR OLD.media_version IS DISTINCT FROM NEW.media_version)
EXECUTE FUNCTION sync_items();

-- A new library entry: its version, set after the insert (an INSERT ... ON CONFLICT DO NOTHING that
-- inserts nothing fires no AFTER trigger), and the end of an earlier removal's tombstone.
CREATE FUNCTION sync_library_entry_added() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE library_entries SET version = nextval('sync_version_seq')
        WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
    DELETE FROM library_removals WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
    RETURN NULL;
END
$$;

CREATE TRIGGER library_entries_sync_insert AFTER INSERT ON library_entries
FOR EACH ROW EXECUTE FUNCTION sync_library_entry_added();

CREATE TRIGGER library_entries_sync_update BEFORE UPDATE OF added_at, via ON library_entries
FOR EACH ROW
WHEN (OLD.added_at IS DISTINCT FROM NEW.added_at OR OLD.via IS DISTINCT FROM NEW.via)
EXECUTE FUNCTION sync_row_version();

CREATE FUNCTION sync_library_entry_removed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO library_removals (user_id, item_id, version, removed_at)
        VALUES (OLD.user_id, OLD.item_id, nextval('sync_version_seq'),
                CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000 AS BIGINT))
        ON CONFLICT (user_id, item_id) DO UPDATE SET version = excluded.version, removed_at = excluded.removed_at;
    RETURN NULL;
END
$$;

CREATE TRIGGER library_entries_sync_delete AFTER DELETE ON library_entries
FOR EACH ROW EXECUTE FUNCTION sync_library_entry_removed();

CREATE TRIGGER playlists_sync_insert BEFORE INSERT ON playlists
FOR EACH ROW EXECUTE FUNCTION sync_row_version();

CREATE TRIGGER playlists_sync_update BEFORE UPDATE OF name, description, updated_at ON playlists
FOR EACH ROW
WHEN (OLD.name IS DISTINCT FROM NEW.name OR OLD.description IS DISTINCT FROM NEW.description
    OR OLD.updated_at IS DISTINCT FROM NEW.updated_at)
EXECUTE FUNCTION sync_row_version();

-- An entry added, moved or removed: the playlist's (or both playlists') version.
CREATE FUNCTION sync_playlist_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE playlists SET version = nextval('sync_version_seq') WHERE id = NEW.playlist_id;
    ELSIF TG_OP = 'UPDATE' THEN
        UPDATE playlists SET version = nextval('sync_version_seq')
            WHERE id = NEW.playlist_id OR id = OLD.playlist_id;
    ELSE
        UPDATE playlists SET version = nextval('sync_version_seq') WHERE id = OLD.playlist_id;
    END IF;
    RETURN NULL;
END
$$;

CREATE TRIGGER playlist_entries_sync_insert AFTER INSERT ON playlist_entries
FOR EACH ROW EXECUTE FUNCTION sync_playlist_entry();

CREATE TRIGGER playlist_entries_sync_update AFTER UPDATE OF playlist_id, item_id, position ON playlist_entries
FOR EACH ROW
WHEN (OLD.playlist_id IS DISTINCT FROM NEW.playlist_id OR OLD.item_id IS DISTINCT FROM NEW.item_id
    OR OLD.position IS DISTINCT FROM NEW.position)
EXECUTE FUNCTION sync_playlist_entry();

CREATE TRIGGER playlist_entries_sync_delete AFTER DELETE ON playlist_entries
FOR EACH ROW EXECUTE FUNCTION sync_playlist_entry();
