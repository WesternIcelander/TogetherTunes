package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.http.HttpError;
import java.nio.file.Files;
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
 * Purges deleted accounts ({@code docs/auth.md#purging-a-deleted-user}): removes a tombstone left by
 * {@link AccountDeleter} everywhere, by hand ({@code POST /api/admin/users/{id}/purge}) or, from the
 * retention sweep, automatically once no audit row relating to it is left ({@link #purgeUnaudited}).
 *
 * <p>In one transaction:
 * <ol>
 *   <li>{@code 404 user_not_found} unless a {@code users} row with this id exists (the stand-in
 *       {@link #PURGED_USER_ID} can't be purged), {@code 409 not_deleted} unless it is a tombstone.</li>
 *   <li>Rows that stay for others and credit the user ({@link #CREDITS}: items and entries they added,
 *       pins, item links, invites they made or used, bans they placed, imports they started) are
 *       handed to one shared tombstone, {@link #PURGED_USER_ID} (created on the first purge), which
 *       every actor builder shows as "Deleted user" like any tombstone. Not {@code NULL}:
 *       {@code items} and {@code queue_entries} have a CHECK that exactly one of the user and guest
 *       columns is set, which SQLite can't change without rebuilding both tables.</li>
 *   <li>What only existed for them goes (their library import rows and uploads; everything else
 *       personal already went with the delete, and the {@code ON DELETE CASCADE} keys catch the rest).</li>
 *   <li>Every audit row relating to them ({@link #relatedAudit}: as actor, in the target or named in
 *       the details) is deleted, then the {@code users} row itself.</li>
 *   <li>One audit row {@value #AUDIT_PURGED} is written (actor: the admin, or none for the automatic
 *       purge; target: the id; no username). It is the only row left holding their id.</li>
 * </ol>
 * After the commit, a profile picture file still there is removed (the delete already removed it).
 */
public final class UserPurge {
    private static final System.Logger LOG = System.getLogger(UserPurge.class.getName());

    /** Audit action of a purge (actor: the admin, or none for the automatic one; target: the user id). */
    public static final String AUDIT_PURGED = "user.purged";
    /** Details {@code reason} of the automatic purge's audit row. */
    public static final String REASON_RETENTION = "retention";
    /**
     * The tombstone that stands in for every purged user: the rows that credited a purged user point
     * at it. Created by the first purge (not by a migration: an empty {@code users} table means
     * first-run setup). Never listed, never purged.
     */
    public static final String PURGED_USER_ID = "00000000-0000-7000-8000-000000000000";

    /**
     * Columns that credit a user on rows that stay for others; a purge points them at
     * {@link #PURGED_USER_ID}. With the {@code ON DELETE CASCADE} keys (their personal rows), these
     * are every foreign key to {@code users} (the rooms they owned went with the delete).
     */
    static final List<String[]> CREDITS = List.of(
            new String[] {"items", "added_by_user_id"},
            new String[] {"items", "pinned_by_user_id"},
            new String[] {"queue_entries", "added_by_user_id"},
            new String[] {"item_links", "added_by"},
            new String[] {"invites", "created_by_user_id"},
            new String[] {"invites", "used_by_user_id"},
            new String[] {"room_bans", "created_by_user_id"},
            new String[] {"library_imports", "started_by_user_id"});

    /** Runs before a purge, outside its transaction (e.g. removing leftover uploads with their files). */
    @FunctionalInterface
    public interface Cleanup {
        void run(String userId) throws Exception;
    }

    private final Database db;
    private final Clock clock;
    private volatile Avatars avatars;
    private volatile Cleanup before = userId -> { };

    public UserPurge(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The profile pictures, of which a file still there goes after the purge. */
    public UserPurge avatars(Avatars avatars) {
        this.avatars = avatars;
        return this;
    }

    /** Runs {@code cleanup} before every purge. */
    public UserPurge before(Cleanup cleanup) {
        this.before = Objects.requireNonNull(cleanup);
        return this;
    }

    /**
     * The audit rows relating to the user whose id is the SQL expression {@code idExpr}, on
     * {@code audit_log a}: they acted, or their id is in the target or the details. The purge deletes
     * exactly these rows, and the automatic purge waits until there are none, so the two can't disagree.
     */
    static String relatedAudit(String idExpr) {
        return "(a.actor_user_id = " + idExpr + " OR a.target LIKE '%' || " + idExpr + " || '%'"
                + " OR a.details_json LIKE '%' || " + idExpr + " || '%')";
    }

    /**
     * Purges deleted user {@code userId} by hand.
     *
     * @param actorUserId the admin
     * @param clientIp    for the audit row only
     * @throws HttpError {@code 404 user_not_found}, {@code 409 not_deleted}
     */
    public void purge(String userId, String actorUserId, String clientIp) throws Exception {
        db.read(c -> {
            check(c, userId);
            return null;
        });
        before.run(userId);
        long now = EpochMs.now(clock);
        db.write(c -> purge(c, userId, actorUserId, clientIp, now, null, false));
        removeFile(userId);
    }

    /**
     * The automatic purge (a retention chore): every deleted user with no audit row relating to them
     * left ({@code retention.auditDays} removed the last one) is purged, with no actor. Each is
     * re-checked inside its purge transaction; one that fails is logged and left for the next sweep.
     *
     * @return how many were purged
     */
    public int purgeUnaudited() throws SQLException {
        List<String> candidates = db.read(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT u.id FROM users u WHERE u.deleted_at IS NOT NULL"
                    + " AND u.id <> ? AND NOT EXISTS (SELECT 1 FROM audit_log a WHERE " + relatedAudit("u.id") + ")"
                    + " ORDER BY u.id")) {
                ps.setString(1, PURGED_USER_ID);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        });
        int purged = 0;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reason", REASON_RETENTION);
        for (String userId : candidates) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            try {
                before.run(userId);
                long now = EpochMs.now(clock);
                if (db.write(c -> purge(c, userId, null, null, now, details, true))) {
                    purged++;
                    removeFile(userId);
                }
            } catch (HttpError e) {
                // purged or restored meanwhile
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "Could not purge deleted user " + userId + ": " + e, e);
            }
        }
        return purged;
    }

    /** {@code 404 user_not_found}, {@code 409 not_deleted}. */
    private static void check(Connection c, String userId) throws SQLException {
        if (userId == null || PURGED_USER_ID.equals(userId)) {
            throw notFound();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT deleted_at FROM users WHERE id = ?")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw notFound();
                }
                rs.getLong(1);
                if (rs.wasNull()) {
                    throw new HttpError(409, "not_deleted", "Only a deleted account can be purged; delete it first");
                }
            }
        }
    }

    private static HttpError notFound() {
        return new HttpError(404, "user_not_found", "No such user");
    }

    /**
     * The purge, in the caller's transaction.
     *
     * @param onlyIfUnaudited the automatic purge: do nothing (and return {@code false}) while an audit
     *                        row relating to the user is left
     * @return whether the user was purged
     */
    static boolean purge(Connection c, String userId, String actorUserId, String ip, long now,
                         Map<String, ?> details, boolean onlyIfUnaudited) throws SQLException {
        check(c, userId);
        if (onlyIfUnaudited) {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM audit_log a WHERE " + relatedAudit("?"))) {
                setId(ps, userId, 3);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return false;
                    }
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM rooms WHERE owner_id = ? OR alone_user_id = ?")) {
            ps.setString(1, userId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getLong(1) > 0) {
                    throw new IllegalStateException("Deleted user " + userId + " still owns a room");
                }
            }
        }
        ensureStandIn(c, now);
        for (String[] credit : CREDITS) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + credit[0] + " SET " + credit[1] + " = ? WHERE "
                    + credit[1] + " = ?")) {
                ps.setString(1, PURGED_USER_ID);
                ps.setString(2, userId);
                ps.executeUpdate();
            }
        }
        for (String sql : new String[] {
                "DELETE FROM library_imports WHERE user_id = ?",
                "DELETE FROM uploads WHERE user_id = ?"}) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, userId);
                ps.executeUpdate();
            }
        }
        // Bans held against them (gone with the delete already; their IP rows share the subject).
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM room_bans WHERE subject = ?"
                + " OR (target_kind = 'user' AND target = ?)")) {
            ps.setString(1, "u:" + userId);
            ps.setString(2, userId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM audit_log WHERE id IN (SELECT a.id FROM audit_log a"
                + " WHERE " + relatedAudit("?") + ")")) {
            setId(ps, userId, 3);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE id = ? AND deleted_at IS NOT NULL")) {
            ps.setString(1, userId);
            if (ps.executeUpdate() != 1) {
                throw notFound(); // purged by someone else meanwhile
            }
        }
        // The library's offline sync state (docs/apps.md#offline-sync): the removal tombstones (the
        // library entries cascading away with the user row make some) and the sync floor.
        for (String sql : new String[] {
                "DELETE FROM library_removals WHERE user_id = ?",
                "DELETE FROM library_sync_floors WHERE user_id = ?"}) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, userId);
                ps.executeUpdate();
            }
        }
        AuditLog.write(c, now, actorUserId, null, ip, AUDIT_PURGED, userId, details);
        return true;
    }

    /** Creates the {@link #PURGED_USER_ID} tombstone if it isn't there yet. */
    private static void ensureStandIn(Connection c, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO users (id, username, display_name, email, created_at,"
                + " disabled, deleted_at) VALUES (?, ?, ?, NULL, ?, 1, ?) ON CONFLICT (id) DO NOTHING")) {
            ps.setString(1, PURGED_USER_ID);
            ps.setString(2, "deleted:" + PURGED_USER_ID);
            ps.setString(3, ActorRef.DELETED_NAME);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.executeUpdate();
        }
    }

    private static void setId(PreparedStatement ps, String userId, int times) throws SQLException {
        for (int i = 1; i <= times; i++) {
            ps.setString(i, userId);
        }
    }

    private void removeFile(String userId) {
        Avatars av = avatars;
        if (av == null) {
            return;
        }
        try {
            Files.deleteIfExists(av.file(userId));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove the profile picture file of purged user " + userId, e);
        }
    }
}
