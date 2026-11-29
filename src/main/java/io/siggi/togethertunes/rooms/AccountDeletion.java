package io.siggi.togethertunes.rooms;

import io.siggi.togethertunes.auth.AccountDeleter;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.AuditLog;
import io.siggi.togethertunes.auth.Avatars;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.library.LibraryImports;
import io.siggi.togethertunes.library.Uploads;
import io.siggi.togethertunes.retention.References;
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
 * Deletes accounts ({@code docs/auth.md#deleting-an-account}, {@link AccountDeleter}): the service
 * behind {@code DELETE /api/me} and {@code DELETE /api/admin/users/{id}}.
 *
 * <p>In order:
 * <ol>
 *   <li>{@link Users#beginDelete}: {@code 404 user_not_found}, {@code 409 last_admin}; the account is
 *       disabled and logged out everywhere, so it can't act while the rest goes.</li>
 *   <li>Its room sockets end at once ({@code kicked session_ended}, {@link RoomSocket#endUser}).</li>
 *   <li>The rooms it owns are deleted exactly as when an owner deletes one
 *       ({@link RoomsApi#deleteRoom}: listeners get the deleted-room choice, outputs stop), then its
 *       alone room.</li>
 *   <li>Its autoplay selections are deleted (first, so no room's autoplay picks their songs again).
 *       Then in every other room where it had waiting entries (queued or suggested), votes, skip
 *       votes, selections, a member row or a ban or timeout, on the room's executor (so the live
 *       state follows): those entries are removed (as a withdraw), its votes, role and restrictions
 *       deleted, the autoplay refilled, and the room's clients get the full state again
 *       ({@link RoomEvent.AccountDeleted}).</li>
 *   <li>A running library import for it is cancelled, its uploads are deleted with their files.</li>
 *   <li>One transaction removes everything personal that is left (library, playlists with Liked
 *       Songs, autoplay selections, alone session, play history, memberships, bans, votes, settings,
 *       login methods, roles, sessions; pending invites it made are revoked), forgets the names its
 *       entries (requests are entries) were made under, turns the {@code users} row into a tombstone
 *       ({@link Users#tombstone}) and writes the audit row ({@value AccountDeleter#AUDIT_DELETED},
 *       details: the username at the time).</li>
 *   <li>After the commit its profile picture file goes.</li>
 * </ol>
 *
 * <p>What stays: the items it added (for everyone who has them; an item nobody references any more
 * falls to the retention sweep), entries that played in other rooms (requests included), audit rows,
 * item links and pins. They now credit the tombstone, which every actor builder shows as
 * "Deleted user" ({@link io.siggi.togethertunes.auth.ActorRef#deletedUser}). If a step fails, the
 * account stays disabled and the delete can be run again.
 */
public final class AccountDeletion implements AccountDeleter {
    private static final System.Logger LOG = System.getLogger(AccountDeletion.class.getName());

    private final Database db;
    private final Users users;
    private final RoomRegistry registry;
    private final RoomsApi roomsApi;
    private final Clock clock;
    private volatile RoomSocket sockets;
    private volatile Uploads uploads;
    private volatile LibraryImports imports;
    private volatile Avatars avatars;

    public AccountDeletion(Database db, Users users, RoomRegistry registry, RoomsApi roomsApi, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.users = Objects.requireNonNull(users);
        this.registry = Objects.requireNonNull(registry);
        this.roomsApi = Objects.requireNonNull(roomsApi);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The room WebSocket, whose sockets of a deleted account end at once. */
    public AccountDeletion sockets(RoomSocket sockets) {
        this.sockets = sockets;
        return this;
    }

    /** The uploads, whose rows and part files of a deleted account go. */
    public AccountDeletion uploads(Uploads uploads) {
        this.uploads = uploads;
        return this;
    }

    /** The library imports, of which a running one for a deleted account is cancelled. */
    public AccountDeletion imports(LibraryImports imports) {
        this.imports = imports;
        return this;
    }

    /** The profile pictures, whose file of a deleted account goes. */
    public AccountDeletion avatars(Avatars avatars) {
        this.avatars = avatars;
        return this;
    }

    @Override
    public void delete(String userId, String actorUserId, String clientIp) throws Exception {
        Users.UserView user = users.beginDelete(userId);
        RoomSocket s = sockets;
        if (s != null) {
            s.endUser(userId);
        }
        Actor.User owner = new Actor.User(userId, "account-deletion", Actor.Via.COOKIE);
        List<String> owned = ids("SELECT id FROM rooms WHERE owner_id = ? AND alone_user_id IS NULL ORDER BY id", userId);
        for (String roomId : owned) {
            try {
                roomsApi.deleteRoom(owner, roomId, clientIp);
            } catch (HttpError e) {
                if (e.status() != 404) {
                    throw e;
                }
            }
        }
        deleteAloneRoom(userId);
        List<String> others = roomsOf(userId);
        // Selections go first: the rooms' autoplay refresh below must not pick their songs again.
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM room_autoplay_selections WHERE user_id = ?")) {
                ps.setString(1, userId);
                return ps.executeUpdate();
            }
        });
        for (String roomId : others) {
            try {
                registry.call(roomId, tx -> {
                    cleanRoom(tx, userId);
                    return null;
                });
            } catch (HttpError e) {
                if (e.status() != 404) {
                    throw e;
                }
            }
        }
        LibraryImports li = imports;
        if (li != null) {
            try {
                li.cancel(actorUserId, userId);
            } catch (HttpError e) {
                // none, or not running
            }
        }
        Uploads up = uploads;
        if (up != null) {
            up.deleteOfUser(userId);
        }
        long now = EpochMs.now(clock);
        db.write(c -> {
            wipe(c, userId, now);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("username", user.username());
            details.put("roomsDeleted", owned.size());
            AuditLog.write(c, now, actorUserId, null, clientIp, AUDIT_DELETED, userId, details);
            return null;
        });
        Avatars av = avatars;
        if (av != null) {
            try {
                av.remove(userId);
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "Could not remove the profile picture of deleted user " + userId, e);
            }
        }
    }

    /** Deletes the user's alone room on its executor (closing it). */
    private void deleteAloneRoom(String userId) throws Exception {
        String aloneId = db.read(c -> Rooms.aloneRoomOf(c, userId));
        if (aloneId == null) {
            return;
        }
        try {
            registry.call(aloneId, tx -> {
                db.write(c -> {
                    long now = EpochMs.now(clock);
                    References.touchRoomQueue(c, aloneId, now);
                    for (String sql : new String[] {"UPDATE rooms SET current_entry_id = NULL WHERE id = ?",
                            "DELETE FROM rooms WHERE id = ?"}) {
                        try (PreparedStatement ps = c.prepareStatement(sql)) {
                            ps.setString(1, aloneId);
                            ps.executeUpdate();
                        }
                    }
                    return null;
                });
                tx.closeRoom();
                return null;
            });
        } catch (HttpError e) {
            if (e.status() != 404) {
                throw e;
            }
        }
    }

    /** The rooms (other than its own) where the user has waiting entries, votes, selections, a role or a restriction. */
    private List<String> roomsOf(String userId) throws SQLException {
        String key = "u:" + userId;
        return db.read(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT room_id FROM queue_entries WHERE added_by_user_id = ? AND state IN ('queued', 'suggested')"
                            + " UNION SELECT q.room_id FROM votes v JOIN queue_entries q ON q.id = v.entry_id"
                            + " WHERE v.voter_user_id = ?"
                            + " UNION SELECT q.room_id FROM skip_votes v JOIN queue_entries q ON q.id = v.entry_id"
                            + " WHERE v.voter_user_id = ?"
                            + " UNION SELECT room_id FROM room_autoplay_selections WHERE user_id = ?"
                            + " UNION SELECT room_id FROM room_members WHERE user_id = ?"
                            + " UNION SELECT room_id FROM room_bans WHERE subject = ?")) {
                for (int i = 1; i <= 5; i++) {
                    ps.setString(i, userId);
                }
                ps.setString(6, key);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            out.sort(null);
            return out;
        });
    }

    /** The user leaves one room, on its executor: the live state and the rows. */
    static void cleanRoom(RoomTx tx, String userId) {
        RoomState s = tx.state();
        String roomId = s.id();
        long now = tx.now();
        List<QueueEntry> waiting = new ArrayList<>(s.queue());
        waiting.addAll(s.suggestions());
        for (QueueEntry e : waiting) {
            if (userId.equals(e.addedByUserId())) {
                tx.persist(c -> {
                    RoomStore.setEntryState(c, roomId, e.id(), QueueEntry.State.REMOVED, null, now);
                    return null;
                });
                s.forget(e.id());
                tx.event(new RoomEvent.EntryStateChanged(e.id(), QueueEntry.State.REMOVED));
            }
        }
        String key = RoomStore.voterKey(userId, null);
        s.removeVoter(key);
        tx.persist(c -> {
            for (String table : new String[] {"votes", "skip_votes"}) {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE voter_user_id = ?"
                        + " AND entry_id IN (SELECT id FROM queue_entries WHERE room_id = ?)")) {
                    ps.setString(1, userId);
                    ps.setString(2, roomId);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM room_members WHERE user_id = ? AND room_id = ?")) {
                ps.setString(1, userId);
                ps.setString(2, roomId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM room_bans WHERE subject = ? AND room_id = ?")) {
                ps.setString(1, key);
                ps.setString(2, roomId);
                ps.executeUpdate();
            }
            return null;
        });
        tx.refreshAutoplay();
        tx.event(new RoomEvent.AccountDeleted(userId));
    }

    /** The personal rows left after the rooms, then the tombstone (inside the caller's transaction). */
    static void wipe(Connection c, String userId, long now) throws SQLException {
        if (!ids(c, "SELECT id FROM rooms WHERE owner_id = ? OR alone_user_id = ?", userId, userId).isEmpty()) {
            throw new IllegalStateException("User " + userId + " still owns a room");
        }
        // Their library and playlists: the items are unreferenced now (the retention clock starts).
        for (String itemId : ids(c, "SELECT item_id FROM library_entries WHERE user_id = ?", userId)) {
            References.touch(c, itemId, now);
        }
        for (String playlistId : ids(c, "SELECT id FROM playlists WHERE owner_id = ?", userId)) {
            References.touchPlaylist(c, playlistId, now);
        }
        String key = "u:" + userId;
        for (String sql : new String[] {
                "DELETE FROM room_autoplay_selections WHERE user_id = ?",
                "DELETE FROM room_autoplay_selections WHERE playlist_id IN (SELECT id FROM playlists WHERE owner_id = ?)",
                "DELETE FROM playlist_entries WHERE playlist_id IN (SELECT id FROM playlists WHERE owner_id = ?)",
                "DELETE FROM playlists WHERE owner_id = ?",
                "DELETE FROM library_entries WHERE user_id = ?",
                "DELETE FROM alone_sessions WHERE user_id = ?",
                "DELETE FROM play_history WHERE user_id = ?",
                "DELETE FROM room_members WHERE user_id = ?",
                "DELETE FROM votes WHERE voter_user_id = ?",
                "DELETE FROM skip_votes WHERE voter_user_id = ?",
                // the name an entry was added under: NULL shows the account's, now "Deleted user"
                "UPDATE queue_entries SET added_by_name = NULL WHERE added_by_user_id = ?"}) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, userId);
                ps.executeUpdate();
            }
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM room_bans WHERE subject = ?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
        Users.tombstone(c, userId, now);
    }

    private List<String> ids(String sql, String userId) throws SQLException {
        return db.read(c -> ids(c, sql, userId));
    }

    private static List<String> ids(Connection c, String sql, String... params) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }
}
