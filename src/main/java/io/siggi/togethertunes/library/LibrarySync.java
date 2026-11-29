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
 * <p>On SQLite every write is serialised, so versions become visible in order. On PostgreSQL the
 * counter is a sequence (no lock held until commit, so no writer waits on another for it): a change
 * whose transaction commits a moment after a later-numbered one was already read by a sync can be
 * missed by that sync (until the entry changes again or the app refetches); transactions here are
 * short, so the window is milliseconds. A lock held until commit would close it, but every item
 * update (ingest) and library write would then wait on one row, and could deadlock with the item
 * row locks the library writes take.
 */
public final class LibrarySync {
    /** The smallest version; a {@code since} below it is unknown ({@code full: true}). */
    public static final long FIRST_VERSION = 1;
    /** Default and largest page of {@link #changes}' upserted entries. */
    public static final int CHANGES_DEFAULT = 200;
    public static final int CHANGES_MAX = 1000;
    /** How long a removal's tombstone is kept; a {@code since} older than the swept ones is answered with {@code full}. */
    public static final long REMOVALS_KEEP_MS = 90L * 24 * 60 * 60 * 1000;

    /** An entry's version: the larger of the entry's own and its item's. */
    private static final String EFFECTIVE = "(CASE WHEN i.sync_version > e.version THEN i.sync_version ELSE e.version END)";

    private final Database db;
    private final Clock clock;

    public LibrarySync(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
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
        return db.read(c -> libraryVersion(c, userId));
    }

    private static long libraryVersion(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT"
                + " (SELECT MAX(version) FROM library_entries WHERE user_id = ?),"
                + " (SELECT MAX(i.sync_version) FROM library_entries e JOIN items i ON i.id = e.item_id"
                + " WHERE e.user_id = ?),"
                + " (SELECT MAX(version) FROM library_removals WHERE user_id = ?),"
                + " (SELECT version FROM library_sync_floors WHERE user_id = ?)")) {
            for (int i = 1; i <= 4; i++) {
                ps.setString(i, userId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                long v = FIRST_VERSION;
                for (int i = 1; i <= 4; i++) {
                    v = Math.max(v, rs.getLong(i));
                }
                return v;
            }
        }
    }

    private static long floor(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version FROM library_sync_floors WHERE user_id = ?")) {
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
            long at = after != null ? after.at() : libraryVersion(c, userId);
            if (since < floor(c, userId) || since > at) {
                return new Changes(after != null ? at : libraryVersion(c, userId), true, null, null, null);
            }
            // The columns of GET /api/library's entries (read by the same Library.entry), then the version.
            StringBuilder sql = new StringBuilder("SELECT " + Library.ItemView.COLUMNS + ", e.added_at, e.via, "
                    + EFFECTIVE + " FROM library_entries e JOIN items i ON i.id = e.item_id"
                    + " WHERE e.user_id = ? AND " + EFFECTIVE + " > ? AND " + EFFECTIVE + " <= ?");
            if (after != null) {
                sql.append(" AND (" + EFFECTIVE + " > ? OR (" + EFFECTIVE + " = ? AND e.item_id > ?))");
            }
            sql.append(" ORDER BY " + EFFECTIVE + ", e.item_id LIMIT ").append(limit + 1);
            List<Library.Entry> upserted = new ArrayList<>();
            long lastVersion = 0;
            String next = null;
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                ps.setString(1, userId);
                ps.setLong(2, since);
                ps.setLong(3, at);
                if (after != null) {
                    ps.setLong(4, after.version());
                    ps.setLong(5, after.version());
                    ps.setString(6, after.itemId());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (upserted.size() == limit) {
                            Library.Entry last = upserted.get(limit - 1);
                            next = new Cursor(at, lastVersion, last.item().id()).toString();
                            break;
                        }
                        upserted.add(Library.entry(rs));
                        lastVersion = rs.getLong(Library.ItemView.COLUMN_COUNT + 3);
                    }
                }
            }
            List<String> removed = new ArrayList<>();
            if (after == null) {
                try (PreparedStatement ps = c.prepareStatement("SELECT item_id FROM library_removals"
                        + " WHERE user_id = ? AND version > ? AND version <= ? ORDER BY version, item_id")) {
                    ps.setString(1, userId);
                    ps.setLong(2, since);
                    ps.setLong(3, at);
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
     * The paging position of {@link #changes}: the version the sync is computed at, and the last
     * entry sent (its version and item id). Written {@code at_version_itemId}.
     */
    private record Cursor(long at, long version, String itemId) {
        static Cursor parse(String s, long since) {
            String[] parts = s.split("_", 3);
            try {
                if (parts.length != 3 || !UuidV7.isValid(parts[2])) {
                    throw new NumberFormatException();
                }
                Cursor c = new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2]);
                if (c.version() <= since || c.version() > c.at()) {
                    throw new NumberFormatException();
                }
                return c;
            } catch (NumberFormatException e) {
                throw new HttpError(400, "invalid_cursor", "Malformed cursor");
            }
        }

        @Override
        public String toString() {
            return at + "_" + version + "_" + itemId;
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
            Map<String, Long> floors = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT user_id, MAX(version) FROM library_removals"
                    + " WHERE removed_at < ? GROUP BY user_id")) {
                ps.setLong(1, cutoff);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        floors.put(rs.getString(1), rs.getLong(2));
                    }
                }
            }
            if (!floors.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_sync_floors (user_id, version)"
                        + " VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET version = CASE"
                        + " WHEN excluded.version > library_sync_floors.version THEN excluded.version"
                        + " ELSE library_sync_floors.version END")) {
                    for (Map.Entry<String, Long> f : floors.entrySet()) {
                        ps.setString(1, f.getKey());
                        ps.setLong(2, f.getValue());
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
