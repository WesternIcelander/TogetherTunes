-- The writing transaction next to each offline sync version (docs/data-model.md#sync-versions).
-- Only PostgreSQL uses these columns: there writers run concurrently, so a version taken from the
-- sequence can become visible after a larger one was already served, and the sync keys rows by the
-- id of the transaction that last wrote them and caps what it serves at the reading snapshot's
-- horizon (migration 0049 for PostgreSQL). SQLite serialises writes, so its versions are exact; it
-- has the columns only so both schemas match, and they stay 0.
ALTER TABLE items ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_entries ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE playlists ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_removals ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
ALTER TABLE library_sync_floors ADD COLUMN sync_xid BIGINT NOT NULL DEFAULT 0;
