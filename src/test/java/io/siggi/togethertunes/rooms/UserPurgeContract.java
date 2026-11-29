package io.siggi.togethertunes.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.auth.AccountDeleter;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.ActorRef;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.AdminApi;
import io.siggi.togethertunes.auth.AuditLog;
import io.siggi.togethertunes.auth.Avatars;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Guests;
import io.siggi.togethertunes.auth.IdentityTickets;
import io.siggi.togethertunes.auth.MeApi;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Roles;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.auth.UserPurge;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.ingest.Tools;
import io.siggi.togethertunes.retention.AuditRetention;
import io.siggi.togethertunes.settings.Settings;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Purging deleted users and audit log retention on a real database and over HTTP ({@link UserPurge},
 * {@link AuditRetention}, {@code POST /api/admin/users/{id}/purge}, {@code GET /api/admin/users?deleted=true};
 * {@code docs/auth.md#purging-a-deleted-user}): after a purge nothing in the database holds the user's
 * id but one {@code user.purged} audit row, while the item another user has and the room history stay,
 * crediting "Deleted user". Audit retention deletes only rows older than the setting ({@code 0}: none),
 * and the automatic purge waits for the last audit row relating to the user.
 */
abstract class UserPurgeContract {
    private static final long T0 = 1_800_000_000_000L;
    private static final long DAY = 24L * 60 * 60 * 1000;

    @TempDir
    Path dir;

    private Database db;
    private RoomRegistry registry;
    private WebServer server;
    private Rooms rooms;
    private Accounts accounts;
    private Sessions sessions;
    private UserPurge purge;
    private AuditRetention auditRetention;
    private final AtomicInteger auditDays = new AtomicInteger(30);
    private Path avatarDir;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(T0);
    private String rootId;
    private String aliceId;
    private String carolId;
    private String root;
    private String alice;
    private double nextPosition = 1;

    protected abstract Database open() throws SQLException;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL",
                "https://tunes.example"), 4, dir).load(null).config();
        db = open();
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        Settings settings = new Settings(db, config);
        Router router = new Router(new ActorResolver(db, settings, clock, false).hook());
        Permissions permissions = new Permissions(db, settings);
        registry = new RoomRegistry(db, clock, PackagerHook.NONE);
        rooms = new Rooms(db, permissions, clock);
        RoomGuests guests = new RoomGuests(db, settings, permissions, rooms, registry);
        RoomsApi roomsApi = new RoomsApi(rooms, registry, permissions, guests, new RequestSearch(db, rooms, guests),
                new RoomHistory(db, rooms, settings::roomsRequestHistoryDays, clock));
        roomsApi.aloneSessions(new AloneSessions(db, rooms, registry, clock),
                new PlayHistory(db, settings::roomsRequestHistoryDays, clock));
        Passwords passwords = new Passwords(new Passwords.Params(64, 1, 1));
        accounts = new Accounts(db, passwords, clock);
        Users users = new Users(db, passwords, clock);
        avatarDir = dir.resolve("avatars");
        Avatars avatars = new Avatars(db, avatarDir, dir.resolve("tmp"), new Tools(null, null), clock);
        AccountDeletion deletion = new AccountDeletion(db, users, registry, roomsApi, clock).avatars(avatars);
        purge = new UserPurge(db, clock).avatars(avatars);
        auditRetention = new AuditRetention(db, auditDays::get, clock);
        MeApi me = new MeApi(accounts, users, permissions, new Guests(db, settings, false), settings,
                new IdentityTickets(clock));
        me.accountDeleter(deletion);
        AdminApi admin = new AdminApi(db, accounts, users, new Roles(db), permissions, settings);
        admin.accountDeleter(deletion);
        admin.userPurge(purge);
        me.register(router);
        admin.register(router);
        roomsApi.register(router);
        server = WebServer.start("127.0.0.1", 0, router, dir.toFile());
        rootId = accounts.createLocal("root", null, "root-password", false, null, "account.register").id();
        aliceId = accounts.createLocal("alice", "Alice", "alice-password", false, null, "account.register").id();
        carolId = accounts.createLocal("carol", "Carol", "carol-password", false, null, "account.register").id();
        sessions = new Sessions(db, clock);
        root = sessions.create(rootId, Actor.Via.BEARER, "test", null).token();
        alice = sessions.create(aliceId, Actor.Via.BEARER, "test", null).token();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        if (registry != null) {
            registry.close();
        }
        if (db != null) {
            db.close();
        }
    }

    // ------------------------------------------------------------------ helpers

    private HttpResponse<String> call(String token, String method, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject ok(int status, String token, String method, String path) throws Exception {
        HttpResponse<String> r = call(token, method, path);
        assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
        return r.body().isEmpty() ? new JsonObject() : JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private void expectError(int status, String code, HttpResponse<String> r) {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonObject("error").get("code")
                .getAsString(), r.body());
    }

    private void sql(String statement, Object... args) throws SQLException {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(statement)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                ps.executeUpdate();
            }
            return null;
        });
    }

    private List<Object> row(String query, Object... args) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(query)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Object> out = new ArrayList<>();
                    while (rs.next()) {
                        for (int col = 1; col <= rs.getMetaData().getColumnCount(); col++) {
                            out.add(rs.getObject(col));
                        }
                    }
                    return out;
                }
            }
        });
    }

    private long count(String query, Object... args) throws SQLException {
        return ((Number) row(query, args).get(0)).longValue();
    }

    private void audit(long at, String actorUserId, String action, String target, Map<String, ?> details)
            throws SQLException {
        db.write(c -> {
            AuditLog.write(c, at, actorUserId, null, null, action, target, details);
            return null;
        });
    }

    private String item(String addedBy) throws SQLException {
        String id = UuidV7.newId();
        sql("INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at, duration_ms) VALUES (?, 'audio', 'Song', 'upload', ?, 1, 'ready', '720p30', 1,"
                + " 60000)", id, addedBy);
        return id;
    }

    private String entry(String roomId, String itemId, String state, String userId) throws SQLException {
        String id = UuidV7.newId();
        sql("INSERT INTO queue_entries (id, room_id, item_id, added_by_user_id, added_at, state, position, pinned,"
                + " played_at, added_by_name, via) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, NULL, 'library')", id, roomId,
                itemId, userId, clock.millis(), state, nextPosition++, state.equals("played") ? clock.millis() : null);
        return id;
    }

    private String room(String ownerId, String name) throws Exception {
        return rooms.create(new Actor.User(ownerId, "s", Actor.Via.BEARER), name, null, null, null, null).id();
    }

    /** Every table and column (as text) of the database that holds {@code value}: "table.column=count". */
    private List<String> holding(String value) throws SQLException {
        return db.read(c -> {
            DatabaseMetaData meta = c.getMetaData();
            String schema = c.getSchema();
            List<String[]> columns = new ArrayList<>();
            try (ResultSet tables = meta.getTables(null, schema, "%", new String[] {"TABLE"})) {
                while (tables.next()) {
                    String table = tables.getString("TABLE_NAME");
                    try (ResultSet cols = meta.getColumns(null, schema, table, "%")) {
                        while (cols.next()) {
                            columns.add(new String[] {table, cols.getString("COLUMN_NAME")});
                        }
                    }
                }
            }
            assertTrue(columns.size() > 100, "columns found: " + columns.size());
            List<String> out = new ArrayList<>();
            for (String[] col : columns) {
                try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM \"" + col[0] + "\" WHERE CAST(\""
                        + col[1] + "\" AS TEXT) LIKE ?")) {
                    ps.setString(1, "%" + value + "%");
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        long n = rs.getLong(1);
                        if (n > 0) {
                            out.add(col[0] + "." + col[1] + "=" + n);
                        }
                    }
                }
            }
            return out;
        });
    }

    private JsonObject historyEntry(String roomId, String entryId) throws Exception {
        JsonArray history = ok(200, alice, "GET", "/api/rooms/" + roomId + "/history").getAsJsonArray("items");
        for (JsonElement e : history) {
            if (e.getAsJsonObject().get("entryId").getAsString().equals(entryId)) {
                return e.getAsJsonObject();
            }
        }
        throw new AssertionError(entryId + " not in " + history);
    }

    // ------------------------------------------------------------------ manual purge

    @Test
    void purgeRemovesTheUserEverywhereAndKeepsWhatOthersUse() throws Exception {
        // Carol added an item Alice has, pinned it, linked it, requested it in Alice's room (it played),
        // banned a guest there and used an invite. Audit rows: Carol as actor, as target, named in details.
        String party = room(aliceId, "Party");
        String shared = item(carolId);
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 1, 'manual')", aliceId, shared);
        sql("UPDATE items SET pinned_at = 1, pinned_by_user_id = ? WHERE id = ?", carolId, shared);
        sql("INSERT INTO item_links (id, item_id, position, kind, url, added_by, added_at) VALUES (?, ?, 1, 'external',"
                + " 'https://example.com/x', ?, 1)", UuidV7.newId(), shared, carolId);
        String played = entry(party, shared, "played", carolId);
        sql("INSERT INTO room_bans (room_id, subject, target_kind, target, created_by_user_id, created_at)"
                + " VALUES (?, 'g:x', 'guest', 'x', ?, 1)", party, carolId);
        sql("INSERT INTO invites (id, code_hash, created_by_user_id, created_at, expires_at, used_by_user_id, used_at)"
                + " VALUES (?, 'h', ?, 1, 2, ?, 1)", UuidV7.newId(), rootId, carolId);
        audit(T0, carolId, "room.updated", party, null);
        audit(T0, rootId, "user.updated", carolId, Map.of("displayName", "Carol"));
        audit(T0, rootId, "room.member_role", party, Map.of("userId", carolId));
        audit(T0, aliceId, "room.updated", party, null); // unrelated, stays
        long before = count("SELECT COUNT(*) FROM audit_log");

        // Not deleted yet: 409; then delete.
        expectError(409, "not_deleted", call(root, "POST", "/api/admin/users/" + carolId + "/purge"));
        assertEquals(0, ok(200, root, "GET", "/api/admin/users?deleted=true").getAsJsonArray("items").size());
        ok(204, root, "DELETE", "/api/admin/users/" + carolId);
        Files.createDirectories(avatarDir);
        Path leftover = avatarDir.resolve(carolId + ".jpg");
        Files.write(leftover, new byte[] {1});

        // Show deleted users: the id and when, nothing else.
        JsonArray deleted = ok(200, root, "GET", "/api/admin/users?deleted=true").getAsJsonArray("items");
        assertEquals(1, deleted.size(), deleted.toString());
        JsonObject tomb = deleted.get(0).getAsJsonObject();
        assertEquals(carolId, tomb.get("id").getAsString());
        assertEquals(T0, tomb.get("deletedAt").getAsLong());
        assertEquals(2, tomb.keySet().size(), tomb.toString());

        // Permissions and unknown ids.
        expectError(403, "forbidden", call(alice, "POST", "/api/admin/users/" + carolId + "/purge"));
        expectError(401, "not_authenticated", call(null, "POST", "/api/admin/users/" + carolId + "/purge"));
        expectError(404, "user_not_found", call(root, "POST", "/api/admin/users/" + UuidV7.newId() + "/purge"));

        ok(204, root, "POST", "/api/admin/users/" + carolId + "/purge");

        // Nothing holds Carol's id but the one user.purged row.
        assertEquals(List.of("audit_log.target=1"), holding(carolId));
        List<Object> purged = row("SELECT actor_user_id, target, details_json FROM audit_log WHERE action = ?",
                UserPurge.AUDIT_PURGED);
        assertEquals(rootId, purged.get(0));
        assertEquals(carolId, purged.get(1));
        assertNull(purged.get(2));
        // Her audit rows (the three above, user.deleted, her registration) are gone; the unrelated one stays.
        assertTrue(count("SELECT COUNT(*) FROM audit_log") < before);
        assertEquals(1, count("SELECT COUNT(*) FROM audit_log WHERE actor_user_id = ? AND action = 'room.updated'",
                aliceId));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_log WHERE action = ?", AccountDeleter.AUDIT_DELETED));
        assertFalse(Files.exists(leftover));

        // What others use stays, crediting "Deleted user".
        assertEquals(1, count("SELECT COUNT(*) FROM library_entries WHERE user_id = ? AND item_id = ?", aliceId, shared));
        assertEquals(UserPurge.PURGED_USER_ID, row("SELECT added_by_user_id FROM items WHERE id = ?", shared).get(0));
        JsonObject by = historyEntry(party, played).getAsJsonObject("addedBy");
        assertEquals("Deleted user", by.get("name").getAsString());
        assertTrue(by.get("deleted").getAsBoolean());
        assertEquals(1, count("SELECT COUNT(*) FROM room_bans WHERE room_id = ?", party));
        assertEquals(1, count("SELECT COUNT(*) FROM item_links WHERE item_id = ?", shared));

        // Gone from the listing (the stand-in never shows), purged twice or the stand-in: 404.
        assertEquals(0, ok(200, root, "GET", "/api/admin/users?deleted=true").getAsJsonArray("items").size());
        expectError(404, "user_not_found", call(root, "POST", "/api/admin/users/" + carolId + "/purge"));
        expectError(404, "user_not_found", call(root, "POST", "/api/admin/users/" + UserPurge.PURGED_USER_ID
                + "/purge"));
        expectError(404, "user_not_found", call(root, "GET", "/api/admin/users/" + UserPurge.PURGED_USER_ID));
        assertEquals(2, ok(200, root, "GET", "/api/admin/users").getAsJsonArray("items").size());

        // A second purge reuses the stand-in.
        ok(204, root, "DELETE", "/api/admin/users/" + aliceId);
        ok(204, root, "POST", "/api/admin/users/" + aliceId + "/purge");
        assertEquals(1, count("SELECT COUNT(*) FROM users WHERE id = ?", UserPurge.PURGED_USER_ID));
        assertEquals(List.of("audit_log.target=1"), holding(aliceId));
    }

    // ------------------------------------------------------------------ audit retention

    @Test
    void auditRetentionDeletesOnlyOlderRows() throws Exception {
        sql("DELETE FROM audit_log");
        long now = T0 + 100 * DAY;
        clock.set(now);
        for (int i = 0; i < 3; i++) {
            audit(now - 30 * DAY - 1 - i, rootId, "old", null, null);
        }
        audit(now - 30 * DAY, rootId, "boundary", null, null);
        audit(now - DAY, rootId, "recent", null, null);

        auditDays.set(0);
        assertEquals(0, auditRetention.sweep());
        assertEquals(5, count("SELECT COUNT(*) FROM audit_log"));

        auditDays.set(30);
        auditRetention.batchSize(2); // two batches and a last, short one
        assertEquals(3, auditRetention.sweep());
        assertEquals(List.of("boundary", "recent"), row("SELECT action FROM audit_log ORDER BY at"));
        assertEquals(0, auditRetention.sweep());
    }

    // ------------------------------------------------------------------ automatic purge

    @Test
    void automaticPurgeWaitsForTheLastRelatedAuditRow() throws Exception {
        String party = room(aliceId, "Party");
        String shared = item(carolId);
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 1, 'manual')", aliceId, shared);
        String played = entry(party, shared, "played", carolId);
        ok(204, root, "DELETE", "/api/admin/users/" + carolId); // user.deleted at T0
        audit(T0 + 20 * DAY, rootId, "room.member_removed", party, Map.of("userId", carolId)); // a later one
        assertEquals(0, purge.purgeUnaudited());

        // Day 31: user.deleted is gone, the later row keeps the tombstone.
        clock.set(T0 + 31 * DAY);
        assertTrue(auditRetention.sweep() > 0);
        assertEquals(0, count("SELECT COUNT(*) FROM audit_log WHERE action = ?", AccountDeleter.AUDIT_DELETED));
        assertEquals(0, purge.purgeUnaudited());
        assertEquals(1, count("SELECT COUNT(*) FROM users WHERE id = ?", carolId));

        // Day 51: the last one is gone too, so Carol is purged, by the system.
        clock.set(T0 + 51 * DAY);
        assertTrue(auditRetention.sweep() > 0);
        assertEquals(1, purge.purgeUnaudited());
        assertEquals(0, count("SELECT COUNT(*) FROM users WHERE id = ?", carolId));
        List<Object> purged = row("SELECT actor_user_id, target, details_json FROM audit_log WHERE action = ?",
                UserPurge.AUDIT_PURGED);
        assertNull(purged.get(0));
        assertEquals(carolId, purged.get(1));
        assertTrue(((String) purged.get(2)).contains("\"reason\":\"retention\""), (String) purged.get(2));
        assertEquals(List.of("audit_log.target=1"), holding(carolId));
        alice = sessions.create(aliceId, Actor.Via.BEARER, "test", null).token(); // the first one expired
        assertEquals(ActorRef.DELETED_NAME, historyEntry(party, played).getAsJsonObject("addedBy").get("name")
                .getAsString());
        // The stand-in is never purged; nothing else is left to purge.
        assertEquals(0, purge.purgeUnaudited());
        assertNotNull(row("SELECT id FROM users WHERE id = ?", UserPurge.PURGED_USER_ID).get(0));
    }

    @Test
    void withRetentionOffTombstonesStay() throws Exception {
        auditDays.set(0);
        ok(204, root, "DELETE", "/api/admin/users/" + carolId);
        clock.set(T0 + 10_000 * DAY);
        assertEquals(0, auditRetention.sweep());
        assertEquals(0, purge.purgeUnaudited());
        assertEquals(1, count("SELECT COUNT(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", carolId));
    }
}
