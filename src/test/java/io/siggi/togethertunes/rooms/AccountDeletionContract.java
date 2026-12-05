package io.siggi.togethertunes.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import io.siggi.togethertunes.auth.ActorRefs;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.AdminApi;
import io.siggi.togethertunes.auth.Avatars;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Guests;
import io.siggi.togethertunes.auth.IdentityTickets;
import io.siggi.togethertunes.auth.MeApi;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Roles;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.ingest.Tools;
import io.siggi.togethertunes.settings.Settings;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Account deletion on a real database and over HTTP ({@link AccountDeletion}, {@code DELETE /api/me},
 * {@code DELETE /api/admin/users/{id}}; {@code docs/auth.md#deleting-an-account}): a user with every
 * kind of data is deleted, and afterwards their personal rows are gone, the room they owned is deleted
 * (its listener gets the deleted-room choice), their waiting entry and vote leave the live room, what
 * stays credits "Deleted user", the item another user has stays, the one only they had is unreferenced,
 * their username is free again and they can't log in. Plus the confirmations, the last admin, 404s,
 * permissions and the audit row.
 */
abstract class AccountDeletionContract {
    private static final long T0 = 1_800_000_000_000L;

    @TempDir
    Path dir;

    private Database db;
    private RoomRegistry registry;
    private WebServer server;
    private Rooms rooms;
    private Accounts accounts;
    private Sessions sessions;
    private Path avatarDir;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(T0);
    private String rootId;
    private String aliceId;
    private String carolId;
    private String root;
    private String alice;
    private String carol;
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
        MeApi me = new MeApi(accounts, users, permissions, new Guests(db, settings, false), settings,
                new IdentityTickets(clock));
        me.accountDeleter(deletion);
        AdminApi admin = new AdminApi(db, accounts, users, new Roles(db), permissions, settings);
        admin.accountDeleter(deletion);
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
        carol = sessions.create(carolId, Actor.Via.BEARER, "test", null).token();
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

    private HttpResponse<String> call(String token, String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject ok(int status, String token, String method, String path, String body) throws Exception {
        HttpResponse<String> r = call(token, method, path, body);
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
                + " played_at, added_by_name, via) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 'library')", id, roomId, itemId,
                userId, clock.millis(), state, nextPosition++, state.equals("played") ? clock.millis() : null,
                userId.equals(carolId) ? "Carol" : null);
        return id;
    }

    private String room(String ownerId, String name) throws Exception {
        return rooms.create(new Actor.User(ownerId, "s", Actor.Via.BEARER), name, null, null, null, null).id();
    }

    private void library(String userId, String itemId) throws SQLException {
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 1, 'manual')", userId, itemId);
    }

    private String playlist(String ownerId, String builtin, String... itemIds) throws SQLException {
        String id = UuidV7.newId();
        sql("INSERT INTO playlists (id, owner_id, name, created_at, updated_at, builtin) VALUES (?, ?, 'P', 1, 1, ?)",
                id, ownerId, builtin);
        for (String itemId : itemIds) {
            sql("INSERT INTO playlist_entries (id, playlist_id, item_id, position, added_at) VALUES (?, ?, ?, 1, 1)",
                    UuidV7.newId(), id, itemId);
        }
        return id;
    }

    private long personal(String userId) throws SQLException {
        long n = 0;
        for (String q : PERSONAL) {
            n += count(q, userId);
        }
        return n;
    }

    private static final List<String> PERSONAL = List.of("SELECT COUNT(*) FROM sessions WHERE user_id = ?",
                "SELECT COUNT(*) FROM password_credentials WHERE user_id = ?",
                "SELECT COUNT(*) FROM user_identities WHERE user_id = ?",
                "SELECT COUNT(*) FROM user_roles WHERE user_id = ?",
                "SELECT COUNT(*) FROM user_settings WHERE user_id = ?",
                "SELECT COUNT(*) FROM user_devices WHERE user_id = ?",
                "SELECT COUNT(*) FROM library_entries WHERE user_id = ?",
                "SELECT COUNT(*) FROM playlists WHERE owner_id = ?",
                "SELECT COUNT(*) FROM room_autoplay_selections WHERE user_id = ?",
                "SELECT COUNT(*) FROM alone_sessions WHERE user_id = ?",
                "SELECT COUNT(*) FROM play_history WHERE user_id = ?",
                "SELECT COUNT(*) FROM room_members WHERE user_id = ?",
                "SELECT COUNT(*) FROM votes WHERE voter_user_id = ?",
                "SELECT COUNT(*) FROM skip_votes WHERE voter_user_id = ?",
                "SELECT COUNT(*) FROM rooms WHERE owner_id = ?",
                "SELECT COUNT(*) FROM rooms WHERE alone_user_id = ?",
                "SELECT COUNT(*) FROM room_bans WHERE target = ?",
                "SELECT COUNT(*) FROM queue_entries WHERE added_by_user_id = ? AND state IN ('queued', 'suggested')");

    /** The queries of {@link #personal} that still find rows (for the failure message). */
    private List<String> personalLeft(String userId) throws SQLException {
        List<String> left = new ArrayList<>();
        for (String q : PERSONAL) {
            if (count(q, userId) > 0) {
                left.add(q);
            }
        }
        return left;
    }

    // ------------------------------------------------------------------ the whole account

    @Test
    void deletesEverythingPersonalAndKeepsWhatOthersUse() throws Exception {
        // Alice's room, loaded: Carol is a moderator there, has a waiting request, a vote, an entry that
        // played, and a playlist selected for autoplay.
        String party = room(aliceId, "Party");
        String strict = room(aliceId, "Strict");
        String shared = item(carolId); // Alice has it too
        String lone = item(carolId); // only Carol has it
        library(carolId, shared);
        library(carolId, lone);
        library(aliceId, shared);
        String carolList = playlist(carolId, null, lone);
        playlist(carolId, "likes", shared);
        String aliceQueued = entry(party, item(aliceId), "queued", aliceId);
        String carolQueued = entry(party, lone, "queued", carolId);
        String carolPlayed = entry(party, shared, "played", carolId);
        sql("INSERT INTO votes (entry_id, voter_user_id, value, at) VALUES (?, ?, 1, 1)", aliceQueued, carolId);
        sql("INSERT INTO room_members (room_id, user_id, role, joined_at) VALUES (?, ?, 'moderator', 1)", party, carolId);
        sql("INSERT INTO room_autoplay_selections (room_id, playlist_id, user_id, selected_at) VALUES (?, ?, ?, 1)",
                party, carolList, carolId);
        sql("INSERT INTO room_bans (room_id, subject, target_kind, target, created_at) VALUES (?, ?, 'user', ?, 1)",
                strict, "u:" + carolId, carolId);
        // Login methods, settings, an invite, a picture, history.
        sql("INSERT INTO oidc_providers (id, slug, display_name, issuer, client_id, scopes) VALUES ('p1', 'idp', 'IdP',"
                + " 'https://idp.example', 'tt', 'openid')");
        sql("INSERT INTO user_identities (id, user_id, provider_id, subject, created_at) VALUES (?, ?, 'p1', 'sub-c', 1)",
                UuidV7.newId(), carolId);
        sql("INSERT INTO user_settings (user_id, settings_json, updated_at) VALUES (?, '{}', 1)", carolId);
        sql("INSERT INTO user_devices (user_id, device_id, name, updated_at, last_seen_at)"
                + " VALUES (?, 'carols-phone-1', 'Phone', 1, 1)", carolId);
        String invite = UuidV7.newId();
        sql("INSERT INTO invites (id, code_hash, created_by_user_id, created_at, expires_at) VALUES (?, 'h', ?, 1, ?)",
                invite, carolId, T0 + 86_400_000L);
        sql("INSERT INTO play_history (id, user_id, item_id, room_id, room_name, played_at) VALUES (?, ?, ?, NULL, NULL, 1)",
                UuidV7.newId(), carolId, shared);
        Files.createDirectories(avatarDir);
        Path picture = avatarDir.resolve(carolId + ".jpg");
        Files.write(picture, new byte[] {1, 2, 3});
        sql("UPDATE users SET avatar_version = 5, email = 'carol@example.com' WHERE id = ?", carolId);
        // Carol's own room, with Alice listening in it; Carol's alone room.
        String carolRoom = room(carolId, "Carol's Room");
        ok(200, alice, "POST", "/api/me/play-session/join", "{\"room\":\"" + carolRoom + "\"}");
        ok(200, carol, "GET", "/api/me/play-session", null);
        assertEquals(1, count("SELECT COUNT(*) FROM rooms WHERE alone_user_id = ?", carolId));
        // The live state of the party before.
        registry.call(party, tx -> {
            assertNotNull(tx.state().waitingEntry(carolQueued));
            assertEquals(1, tx.state().voteOf(aliceQueued, "u:" + carolId));
            return null;
        });
        assertTrue(personal(carolId) > 0);

        // A wrong password changes nothing.
        expectError(403, "wrong_password", call(carol, "DELETE", "/api/me", "{\"password\":\"nope-nope-nope\"}"));
        assertEquals(1, count("SELECT COUNT(*) FROM rooms WHERE id = ?", carolRoom));
        ok(200, carol, "GET", "/api/me", null);

        ok(204, carol, "DELETE", "/api/me", "{\"password\":\"carol-password\"}");

        assertEquals(List.of(), personalLeft(carolId), row("SELECT id, room_id, state, section FROM queue_entries"
                + " WHERE added_by_user_id = ?", carolId) + " queued " + carolQueued + " party " + party);
        // The room Carol owned is gone and its listener got the deleted-room choice.
        assertNull(registry.loaded(carolRoom));
        JsonObject aliceSession = ok(200, alice, "GET", "/api/me/play-session", null);
        assertEquals("Carol's Room", aliceSession.getAsJsonObject("deletedRoom").get("name").getAsString());
        // The live party: Carol's request and vote are gone, Alice's entry stays.
        registry.call(party, tx -> {
            assertNull(tx.state().waitingEntry(carolQueued));
            assertNotNull(tx.state().waitingEntry(aliceQueued));
            assertEquals(0, tx.state().voteOf(aliceQueued, "u:" + carolId));
            return null;
        });
        assertEquals("removed", row("SELECT state FROM queue_entries WHERE id = ?", carolQueued).get(0));
        // What stays credits "Deleted user".
        JsonArray history = ok(200, alice, "GET", "/api/rooms/" + party + "/history", null).getAsJsonArray("items");
        JsonObject played = null;
        for (JsonElement e : history) {
            if (e.getAsJsonObject().get("entryId").getAsString().equals(carolPlayed)) {
                played = e.getAsJsonObject();
            }
        }
        assertNotNull(played, history.toString());
        JsonObject by = played.getAsJsonObject("addedBy");
        assertEquals("Deleted user", by.get("name").getAsString());
        assertTrue(by.get("deleted").getAsBoolean());
        assertEquals(carolId, by.get("id").getAsString());
        assertEquals(ActorRef.deletedUser(carolId), new ActorRefs(db).user(carolId));
        assertNull(row("SELECT added_by_name FROM queue_entries WHERE id = ?", carolPlayed).get(0));
        // The tombstone.
        List<Object> user = row("SELECT username, display_name, email, avatar_version, disabled, deleted_at FROM users"
                + " WHERE id = ?", carolId);
        assertEquals("deleted:" + carolId, user.get(0));
        assertEquals("Deleted user", user.get(1));
        assertNull(user.get(2));
        assertNull(user.get(3));
        assertEquals(1L, ((Number) user.get(4)).longValue());
        assertEquals(T0, ((Number) user.get(5)).longValue());
        assertFalse(Files.exists(picture));
        assertNotNull(row("SELECT revoked_at FROM invites WHERE id = ?", invite).get(0));
        // Items: both stay; Alice still has the shared one; the lone one is referenced by nothing.
        assertEquals(2, count("SELECT COUNT(*) FROM items WHERE id IN (?, ?)", shared, lone));
        assertEquals(1, count("SELECT COUNT(*) FROM library_entries WHERE user_id = ? AND item_id = ?", aliceId, shared));
        assertEquals(0, count("SELECT COUNT(*) FROM library_entries WHERE item_id = ?", lone)
                + count("SELECT COUNT(*) FROM playlist_entries WHERE item_id = ?", lone)
                + count("SELECT COUNT(*) FROM queue_entries WHERE item_id = ? AND state IN ('queued', 'suggested',"
                + " 'playing')", lone));
        // Audited, with the username at the time.
        List<Object> audit = row("SELECT actor_user_id, target, details_json FROM audit_log WHERE action = ?",
                AccountDeleter.AUDIT_DELETED);
        assertEquals(carolId, audit.get(0));
        assertEquals(carolId, audit.get(1));
        assertTrue(((String) audit.get(2)).contains("\"username\":\"carol\""), (String) audit.get(2));
        // The old token, login, the admin pages: gone. The username is free again.
        expectError(401, "invalid_token", call(carol, "GET", "/api/me", null));
        assertThrows(HttpError.class, () -> accounts.login("carol", "carol-password", "203.0.113.1"));
        expectError(404, "user_not_found", call(root, "GET", "/api/admin/users/" + carolId, null));
        expectError(404, "user_not_found", call(root, "DELETE", "/api/admin/users/" + carolId, null));
        JsonArray listed = ok(200, root, "GET", "/api/admin/users", null).getAsJsonArray("items");
        assertEquals(2, listed.size(), listed.toString());
        String newCarol = accounts.createLocal("carol", null, "new-carol-password", false, null, "account.register").id();
        assertFalse(newCarol.equals(carolId));
    }

    // ------------------------------------------------------------------ the API's rules

    @Test
    void passwordlessAccountsTypeTheirUsername() throws Exception {
        sql("DELETE FROM password_credentials WHERE user_id = ?", carolId);
        JsonObject me = ok(200, carol, "GET", "/api/me", null);
        assertFalse(me.get("hasPassword").getAsBoolean());
        expectError(422, "confirmation_mismatch", call(carol, "DELETE", "/api/me", "{\"username\":\"caro\"}"));
        expectError(422, "confirmation_mismatch", call(carol, "DELETE", "/api/me", "{\"password\":\"x\"}"));
        ok(204, carol, "DELETE", "/api/me", "{\"username\":\" CAROL \"}");
        assertEquals(1, count("SELECT COUNT(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", carolId));
    }

    @Test
    void adminsDeleteUsersButNotTheLastAdmin() throws Exception {
        assertTrue(ok(200, root, "GET", "/api/me", null).get("hasPassword").getAsBoolean());
        // Only with admin.users; guests and anonymous callers can't delete themselves either.
        expectError(403, "forbidden", call(alice, "DELETE", "/api/admin/users/" + carolId, null));
        expectError(401, "not_authenticated", call(null, "DELETE", "/api/me", "{\"password\":\"x\"}"));
        expectError(404, "user_not_found", call(root, "DELETE", "/api/admin/users/" + UuidV7.newId(), null));
        // The last admin can't go, by either route.
        expectError(409, "last_admin", call(root, "DELETE", "/api/me", "{\"password\":\"root-password\"}"));
        expectError(409, "last_admin", call(root, "DELETE", "/api/admin/users/" + rootId, null));
        assertEquals(0, count("SELECT COUNT(*) FROM users WHERE deleted_at IS NOT NULL"));
        ok(200, root, "GET", "/api/me", null); // still logged in

        ok(204, root, "DELETE", "/api/admin/users/" + carolId, null);
        expectError(401, "invalid_token", call(carol, "GET", "/api/me", null));
        List<Object> audit = row("SELECT actor_user_id, target FROM audit_log WHERE action = ?",
                AccountDeleter.AUDIT_DELETED);
        assertEquals(List.of(rootId, carolId), audit);

        // With a second admin, an admin may delete themselves through the admin route.
        ok(200, root, "PUT", "/api/admin/users/" + aliceId + "/roles", "{\"roleIds\":[\"" + adminRoleId() + "\"]}");
        ok(204, root, "DELETE", "/api/admin/users/" + rootId, null);
        expectError(401, "invalid_token", call(root, "GET", "/api/me", null));
        expectError(409, "last_admin", call(alice, "DELETE", "/api/me", "{\"password\":\"alice-password\"}"));
    }

    private String adminRoleId() throws SQLException {
        return (String) row("SELECT id FROM roles WHERE name = ? AND builtin = 1", BuiltinRoles.ADMIN).get(0);
    }
}
