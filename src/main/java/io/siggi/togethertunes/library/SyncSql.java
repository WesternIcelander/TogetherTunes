package io.siggi.togethertunes.library;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.PostgresDialect;

/**
 * The SQL of the offline sync's versions ({@link LibrarySync}, {@link Playlists.Playlist#version},
 * {@code docs/data-model.md#sync-versions}), which differs between the databases.
 *
 * <p><b>SQLite</b> serialises writes, so a row's version is the server-wide counter's value its
 * trigger set ({@code version} / {@code sync_version}, migration 0047), and a version as served
 * is the largest one visible.
 *
 * <p><b>PostgreSQL</b> runs writers concurrently, so a counter value can become visible after a
 * larger one was already served. There a row's key is the id of the transaction that last wrote it
 * plus one ({@code sync_xid + 1}, set by the triggers of migration 0049), and a version as served is
 * capped at the reading snapshot's horizon ({@code pg_snapshot_xmin}: every transaction below it has
 * finished, any at or above it may still be running): {@code min(horizon, largest key)}. Every
 * write not yet visible to a read comes from a transaction at or above that read's horizon, so its
 * key is above the version the read served: a {@code changes} since that version reports it (and
 * re-sends the visible rows with a key above it, which is harmless), and a playlist's version
 * moves once it commits. Transaction ids only grow, and so does the horizon, so the versions
 * served only grow too.
 */
final class SyncSql {
    /** The reading snapshot's horizon on PostgreSQL (one value per statement), {@code 0} on SQLite (no cap). */
    final String horizon;
    /**
     * The upper end of what a {@code changes} read can see: keys at most this are from transactions
     * that started before the read ({@code pg_snapshot_xmax}); {@code 0} on SQLite (the version
     * itself).
     */
    final String upper;
    /** The key of the library entry {@code e} itself (added, {@code added_at}/{@code via}). */
    final String entryKey;
    private final boolean postgres;

    private SyncSql(boolean postgres) {
        this.postgres = postgres;
        if (postgres) {
            horizon = "(SELECT CAST(CAST(pg_snapshot_xmin(pg_current_snapshot()) AS TEXT) AS BIGINT))";
            upper = "(SELECT CAST(CAST(pg_snapshot_xmax(pg_current_snapshot()) AS TEXT) AS BIGINT))";
        } else {
            horizon = "0";
            upper = "0";
        }
        entryKey = key("e");
    }

    private static final SyncSql SQLITE = new SyncSql(false);
    private static final SyncSql POSTGRES = new SyncSql(true);

    static SyncSql of(Database db) {
        return db.dialect() instanceof PostgresDialect ? POSTGRES : SQLITE;
    }

    /** The key of a library entry, a removal, a floor or a playlist row with alias {@code alias}. */
    String key(String alias) {
        return postgres ? "(" + alias + ".sync_xid + 1)" : alias + ".version";
    }

    /** The key of the item with alias {@code alias}. */
    String itemKey(String alias) {
        return postgres ? "(" + alias + ".sync_xid + 1)" : alias + ".sync_version";
    }

    /** An entry's key as served: the larger of the entry's ({@code e}) and its item's ({@code i}). */
    String effectiveKey() {
        String i = itemKey("i");
        return "(CASE WHEN " + i + " > " + entryKey + " THEN " + i + " ELSE " + entryKey + " END)";
    }

    /** {@code largest}, capped at {@code horizon} when there is one (PostgreSQL). */
    static long cap(long largest, long horizon) {
        return horizon > 0 ? Math.min(largest, horizon) : largest;
    }
}
