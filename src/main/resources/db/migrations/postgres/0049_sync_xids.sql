-- The writing transaction next to each offline sync version (docs/data-model.md#sync-versions).
-- The versions of 0047 come from a sequence that no writer waits on, so a transaction that took
-- version 10 can commit after a reader already saw version 11, and a sync that stored 11 would
-- never ask for 10. So every trigger that sets a version now also records the id of the writing
-- (top-level) transaction, pg_current_xact_id() as a BIGINT, in sync_xid, and the sync keys rows by
-- sync_xid + 1 and caps what it serves at the reading snapshot's horizon
-- (pg_snapshot_xmin(pg_current_snapshot())): every transaction below it has finished, so whatever
-- a read can't see has a key above the version it served (LibrarySync, SyncSql). Rows written
-- before this migration keep 0 (key 1, the first version). library_sync_floors.sync_xid is the
-- newest swept tombstone's. The version columns keep being set (SQLite's schema has them; they are
-- not read on PostgreSQL any more).
ALTER TABLE items ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_entries ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE playlists ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_removals ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_sync_floors ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;

CREATE OR REPLACE FUNCTION sync_items() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.sync_version := nextval('sync_version_seq');
    NEW.sync_xid := CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT);
    RETURN NEW;
END
$$;

-- library_entries (added_at/via) and playlists (insert, name/description/updated_at).
CREATE OR REPLACE FUNCTION sync_row_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.version := nextval('sync_version_seq');
    NEW.sync_xid := CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT);
    RETURN NEW;
END
$$;

CREATE OR REPLACE FUNCTION sync_library_entry_added() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE library_entries SET version = nextval('sync_version_seq'),
            sync_xid = CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT)
        WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
    DELETE FROM library_removals WHERE user_id = NEW.user_id AND item_id = NEW.item_id;
    RETURN NULL;
END
$$;

CREATE OR REPLACE FUNCTION sync_library_entry_removed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO library_removals (user_id, item_id, version, removed_at, sync_xid)
        VALUES (OLD.user_id, OLD.item_id, nextval('sync_version_seq'),
                CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000 AS BIGINT),
                CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT))
        ON CONFLICT (user_id, item_id) DO UPDATE SET version = excluded.version, removed_at = excluded.removed_at,
            sync_xid = excluded.sync_xid;
    RETURN NULL;
END
$$;

CREATE OR REPLACE FUNCTION sync_playlist_entry() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    xid BIGINT := CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT);
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE playlists SET version = nextval('sync_version_seq'), sync_xid = xid WHERE id = NEW.playlist_id;
    ELSIF TG_OP = 'UPDATE' THEN
        UPDATE playlists SET version = nextval('sync_version_seq'), sync_xid = xid
            WHERE id = NEW.playlist_id OR id = OLD.playlist_id;
    ELSE
        UPDATE playlists SET version = nextval('sync_version_seq'), sync_xid = xid WHERE id = OLD.playlist_id;
    END IF;
    RETURN NULL;
END
$$;
