package io.siggi.togethertunes.library;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Offline sync of a user's library for the apps ({@code docs/apps.md#offline-sync}): the user's
 * {@code libraryVersion} and "what changed since" a version.
 *
 * <p>The versions are set by database triggers (migration {@code 0047_sync_versions}) in the
 * same transaction as every change, whichever code path makes it, from one server-wide counter, so
 * they only grow: {@code library_entries.version} (added, or {@code added_at}/{@code via}
 * changed), {@code items.sync_version} (a column the library rows show changed: {@link
 * Library.ItemView#COLUMNS}, and {@code artists_json}), {@code library_removals} (a tombstone per
 * removed entry; re-adding deletes it) and {@code library_sync_floors} (per user, the newest
 * tombstone version swept, see {@link #sweep}). An entry's version is the larger of its own and its
 * item's; the user's {@code libraryVersion} is the largest of their entries', tombstones' and floor
 * (at least {@value #FIRST_VERSION}).
 *
 * <p>On SQLite every write is serialised, so versions become visible in order and a version is the
 * counter's value. On PostgreSQL writers run concurrently (the counter is a sequence), so a change
 * could become visible after a larger version was already served; there the versions are keyed by
 * the writing transaction and capped at the reading snapshot's horizon ({@link SyncSql}), so a
 * change that commits late is still reported by the next sync (a row the app already has may be
 * sent again; its upsert is idempotent).
 */
public final class LibrarySync {
    /** The smallest version; a {@code since} below it is unknown ({@code full: true}). */
    public static final long FIRST_VERSION = 1;
    /** Default and largest page of {@link #changes}' upserted entries. */
    public static final int CHANGES_DEFAULT = 200;
    public static final int CHANGES_MAX = 1000;
    /** How long a removal's tombstone is kept; a {@code since} older than the swept ones is answered with {@code full}. */
    public static final long REMOVALS_KEEP_MS = 90L * 24 * 60 * 60 * 1000;

    private final Database db;
    private final Clock clock;
    private final SyncSql sql;
    /** An entry's version: the larger of the entry's own and its item's. */
    private final String effective;

    public LibrarySync(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
        this.sql = SyncSql.of(db);
        this.effective = sql.effectiveKey();
    }

    /**
     * One answer of {@code GET /api/library/changes}. {@code full}: the app must refetch the whole
     * library ({@code GET /api/library}); {@code upserted}, {@code removed} and {@code nextCursor}
     * are then {@code null} (left out of the JSON). {@code libraryVersion} is the same on every page
     * of one sync: the version the first page was computed at.
     */
    public record Changes(long libraryVersion, boolean full, List<Library.Entry> upserted, List<String> removed,
                          String nextCursor) {
    }

    /** The user's {@code libraryVersion}. */
    public long libraryVersion(String userId) throws SQLException {
        Objects.requireNonNull(userId);
        return db.read(c -> at(c, userId).version());
    }

    /**
     * Where a sync stands: {@code version}, the user's {@code libraryVersion}, and {@code upper},
     * the largest key a {@code changes} read at this point can see (the version itself on SQLite).
     */
    private record At(long version, long upper) {
    }

    private At at(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + sql.horizon + ", " + sql.upper + ","
                + " (SELECT MAX(" + sql.key("e") + ") FROM library_entries e WHERE e.user_id = ?),"
                + " (SELECT MAX(" + sql.itemKey("i") + ") FROM library_entries e JOIN items i ON i.id = e.item_id"
                + " WHERE e.user_id = ?),"
                + " (SELECT MAX(" + sql.key("r") + ") FROM library_removals r WHERE r.user_id = ?),"
                + " (SELECT " + sql.key("f") + " FROM library_sync_floors f WHERE f.user_id = ?)")) {
            for (int i = 1; i <= 4; i++) {
                ps.setString(i, userId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                long horizon = rs.getLong(1);
                long v = FIRST_VERSION;
                for (int i = 3; i <= 6; i++) {
                    v = Math.max(v, rs.getLong(i));
                }
                long version = SyncSql.cap(v, horizon);
                return new At(version, horizon > 0 ? rs.getLong(2) : version);
            }
        }
    }

    private long floor(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + sql.key("f")
                + " FROM library_sync_floors f WHERE f.user_id = ?")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Math.max(FIRST_VERSION, rs.getLong(1)) : FIRST_VERSION;
            }
        }
    }

    /**
     * What changed in the user's library after version {@code since}: the entries added or changed
     * (as {@code GET /api/library} returns them), oldest change first, paged, and on the first page
     * the ids of the items removed. {@code full} when {@code since} is below
     * {@value #FIRST_VERSION}, above the current version, or older than the swept tombstones.
     *
     * @param cursor the previous page's {@code nextCursor}, or {@code null}; {@code 400
     *               invalid_cursor} if malformed or not from a sync at a version {@code >= since}
     * @param limit  1..{@value #CHANGES_MAX}
     */
    public Changes changes(String userId, long since, String cursor, int limit) throws SQLException {
        Objects.requireNonNull(userId);
        if (limit < 1 || limit > CHANGES_MAX) {
            throw new IllegalArgumentException("limit must be 1.." + CHANGES_MAX);
        }
        Cursor after = cursor == null ? null : Cursor.parse(cursor, since);
        return db.read(c -> {
            // The version (and on PostgreSQL its horizon) first: whatever a later statement
            // doesn't see is from a transaction at or above that horizon, so above the version.
            At now = after != null ? new At(after.at(), after.upper()) : at(c, userId);
            long at = now.version();
            if (since < floor(c, userId) || since > at) {
                return new Changes(at, true, null, null, null);
            }
            // The columns of GET /api/library's entries (read by the same Library.entry), then the version.
            StringBuilder query = new StringBuilder("SELECT " + Library.ItemView.COLUMNS + ", e.added_at, e.via, "
                    + effective + " FROM library_entries e JOIN items i ON i.id = e.item_id"
                    + " WHERE e.user_id = ? AND " + effective + " > ? AND " + effective + " <= ?");
            if (after != null) {
                query.append(" AND (" + effective + " > ? OR (" + effective + " = ? AND e.item_id > ?))");
            }
            query.append(" ORDER BY " + effective + ", e.item_id LIMIT ").append(limit + 1);
            List<Library.Entry> upserted = new ArrayList<>();
            long lastVersion = 0;
            String next = null;
            try (PreparedStatement ps = c.prepareStatement(query.toString())) {
                ps.setString(1, userId);
                ps.setLong(2, since);
                ps.setLong(3, now.upper());
                if (after != null) {
                    ps.setLong(4, after.version());
                    ps.setLong(5, after.version());
                    ps.setString(6, after.itemId());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (upserted.size() == limit) {
                            Library.Entry last = upserted.get(limit - 1);
                            next = new Cursor(at, now.upper(), lastVersion, last.item().id()).toString();
                            break;
                        }
                        upserted.add(Library.entry(rs));
                        lastVersion = rs.getLong(Library.ItemView.COLUMN_COUNT + 3);
                    }
                }
            }
            List<String> removed = new ArrayList<>();
            if (after == null) {
                String key = sql.key("r");
                try (PreparedStatement ps = c.prepareStatement("SELECT r.item_id FROM library_removals r"
                        + " WHERE r.user_id = ? AND " + key + " > ? AND " + key + " <= ?"
                        + " ORDER BY " + key + ", r.item_id")) {
                    ps.setString(1, userId);
                    ps.setLong(2, since);
                    ps.setLong(3, now.upper());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            removed.add(rs.getString(1));
                        }
                    }
                }
            }
            return new Changes(at, false, List.copyOf(upserted), List.copyOf(removed), next);
        });
    }

    /**
     * The paging position of {@link #changes}: the version the sync is computed at, the largest key
     * its first page could see (on SQLite the version itself), and the last entry sent (its key and
     * item id). Written {@code at_upper_version_itemId}.
     */
    private record Cursor(long at, long upper, long version, String itemId) {
        static Cursor parse(String s, long since) {
            String[] parts = s.split("_", 4);
            try {
                if (parts.length != 4 || !UuidV7.isValid(parts[3])) {
                    throw new NumberFormatException();
                }
                Cursor c = new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]), Long.parseLong(parts[2]),
                        parts[3]);
                if (c.version() <= since || c.version() > c.upper() || c.at() > c.upper() || c.at() < since) {
                    throw new NumberFormatException();
                }
                return c;
            } catch (NumberFormatException e) {
                throw new HttpError(400, "invalid_cursor", "Malformed cursor");
            }
        }

        @Override
        public String toString() {
            return at + "_" + upper + "_" + version + "_" + itemId;
        }
    }

    /**
     * Deletes removal tombstones older than {@value #REMOVALS_KEEP_MS} ms; each user's floor
     * becomes the newest version swept, so a {@code since} below it is answered with {@code full}.
     * Also forgets the floors of users that no longer exist. Run by the retention sweeper.
     *
     * @return how many tombstones were deleted
     */
    public int sweep() throws SQLException {
        long cutoff = EpochMs.now(clock) - REMOVALS_KEEP_MS;
        return db.write(c -> {
            // Per user, the newest swept version on both databases' terms (SyncSql).
            Map<String, long[]> floors = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT user_id, MAX(version), MAX(sync_xid)"
                    + " FROM library_removals WHERE removed_at < ? GROUP BY user_id")) {
                ps.setLong(1, cutoff);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        floors.put(rs.getString(1), new long[]{rs.getLong(2), rs.getLong(3)});
                    }
                }
            }
            if (!floors.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_sync_floors"
                        + " (user_id, version, sync_xid) VALUES (?, ?, ?) ON CONFLICT (user_id) DO UPDATE SET"
                        + " version = CASE WHEN excluded.version > library_sync_floors.version"
                        + " THEN excluded.version ELSE library_sync_floors.version END,"
                        + " sync_xid = CASE WHEN excluded.sync_xid > library_sync_floors.sync_xid"
                        + " THEN excluded.sync_xid ELSE library_sync_floors.sync_xid END")) {
                    for (Map.Entry<String, long[]> f : floors.entrySet()) {
                        ps.setString(1, f.getKey());
                        ps.setLong(2, f.getValue()[0]);
                        ps.setLong(3, f.getValue()[1]);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            int n;
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM library_removals WHERE removed_at < ?")) {
                ps.setLong(1, cutoff);
                n = ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM library_sync_floors"
                    + " WHERE NOT EXISTS (SELECT 1 FROM users u WHERE u.id = library_sync_floors.user_id)")) {
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM library_removals"
                    + " WHERE NOT EXISTS (SELECT 1 FROM users u WHERE u.id = library_removals.user_id)")) {
                ps.executeUpdate();
            }
            return n;
        });
    }
}
