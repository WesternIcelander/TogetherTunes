package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.AdminApi;
import io.siggi.togethertunes.auth.AuthApi;
import io.siggi.togethertunes.auth.AuthRateLimits;
import io.siggi.togethertunes.auth.Avatars;
import io.siggi.togethertunes.auth.AvatarsApi;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Guests;
import io.siggi.togethertunes.auth.IdentityTickets;
import io.siggi.togethertunes.auth.MeApi;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Roles;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.auth.SetupApi;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.Csrf;
import io.siggi.togethertunes.http.RateLimiter;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.ingest.Tools;
import io.siggi.togethertunes.settings.Settings;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Profile pictures over HTTP ({@link AvatarsApi}, {@link Avatars}; {@code docs/api.md#profile-pictures}):
 * upload (re-encoded by ffmpeg to a 256×256 JPEG, transparency flattened), the checks (not square,
 * not an image, too big, guests and anonymous visitors), removal by the user and by an admin with the
 * audit rows, an admin changing someone's picture, {@code avatarUrl} in {@code GET /api/me} and the admin
 * user DTOs, and serving (versioned URL, cache headers,
 * HEAD, bad ids).
 */
class AvatarsApiTest {
    private static final String PUBLIC_BASE_URL = "https://tunes.example";

    @TempDir
    Path dir;

    private Database database;
    private WebServer server;
    private Path avatarDir;
    private Avatars avatars;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private String admin;
    private String adminId;
    private String bob;
    private String bobId;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL", PUBLIC_BASE_URL), 4, dir)
                .load(null).config();
        database = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(database);
        BuiltinRoles.ensure(database);
        Settings settings = new Settings(database, config);
        ActorResolver actors = new ActorResolver(database, settings, clock, config.secureCookies());
        Passwords passwords = new Passwords(new Passwords.Params(64, 1, 1));
        Accounts accounts = new Accounts(database, passwords, clock);
        Sessions sessions = new Sessions(database, clock);
        AuthRateLimits limits = new AuthRateLimits(new RateLimiter("setup", 1000, 1, clock),
                new RateLimiter("register", 1000, 1, clock), new RateLimiter("login", 1000, 1, clock));
        Users users = new Users(database, passwords, clock);
        Permissions permissions = new Permissions(database, settings);
        Guests guests = new Guests(database, settings, config.secureCookies());
        avatarDir = dir.resolve("data").resolve("avatars");
        avatars = new Avatars(database, avatarDir, dir.resolve("data").resolve("tmp"),
                new Tools(TestUploads.onPath("ffmpeg"), null), clock);
        MeApi me = new MeApi(accounts, users, permissions, guests, settings, new IdentityTickets(clock));
        me.avatars(new AvatarsApi(avatars, accounts, permissions));
        Router router = new Router(actors.hook(),
                new Csrf(PUBLIC_BASE_URL, List.of(ActorResolver.SESSION_COOKIE, ActorResolver.GUEST_COOKIE)).hook());
        new SetupApi(accounts, sessions, config.secureCookies(), limits).register(router);
        new AuthApi(accounts, sessions, settings, config.secureCookies(), limits).register(router);
        me.register(router);
        new AdminApi(database, accounts, users, new Roles(database), permissions, settings).register(router);
        server = WebServer.start("127.0.0.1", 0, router, dir.toFile());

        HttpResponse<byte[]> created = send("POST", "/api/setup", json("{\"username\":\"siggi\",\"password\":\"correct horse\"}"), null);
        assertEquals(201, created.statusCode());
        admin = cookie(created);
        adminId = body(created).getAsJsonObject("user").get("id").getAsString();
        call(200, "PATCH", "/api/admin/settings", "{\"registration.mode\":\"open\"}", admin);
        HttpResponse<byte[]> registered = send("POST", "/api/auth/register",
                json("{\"username\":\"bob\",\"password\":\"bob-password-1\"}"), null);
        assertEquals(201, registered.statusCode(), text(registered));
        bob = cookie(registered);
        bobId = body(registered).getAsJsonObject("user").get("id").getAsString();
    }

    @AfterEach
    void tearDown() {
        server.close();
        database.close();
    }

    private static boolean hasFfmpeg() {
        return TestUploads.onPath("ffmpeg") != null;
    }

    // ------------------------------------------------------------------ tests

    @Test
    void uploadMakesA256JpegWithTransparencyFlattened() throws Exception {
        assumeTrue(hasFfmpeg(), "ffmpeg");
        // 300×300: the left half transparent, the right half opaque red
        BufferedImage img = new BufferedImage(300, 300, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 300; y++) {
            for (int x = 150; x < 300; x++) {
                img.setRGB(x, y, 0xFFFF0000);
            }
        }
        JsonObject r = putAvatar(200, png(img), bob);
        String url = r.get("avatarUrl").getAsString();
        assertEquals("/avatars/" + bobId + ".jpg?v=" + clock.millis(), url);

        Path file = avatarDir.resolve(bobId + ".jpg");
        BufferedImage stored = ImageIO.read(file.toFile());
        assertEquals(256, stored.getWidth());
        assertEquals(256, stored.getHeight());
        int left = stored.getRGB(40, 128);
        int right = stored.getRGB(216, 128);
        assertNear(0x80, (left >> 16) & 0xFF, "grey left (red)");
        assertNear(0x80, (left >> 8) & 0xFF, "grey left (green)");
        assertNear(0x80, left & 0xFF, "grey left (blue)");
        assertTrue(((right >> 16) & 0xFF) > 200 && ((right >> 8) & 0xFF) < 60, Integer.toHexString(right));
        // nothing left over from the upload
        try (var s = Files.list(dir.resolve("data").resolve("tmp"))) {
            assertEquals(0, s.count());
        }
        try (var s = Files.list(avatarDir)) {
            assertEquals(1, s.count());
        }

        // GET /api/me has it; the audit row has no image in it
        assertEquals(url, call(200, "GET", "/api/me", null, bob).get("avatarUrl").getAsString());
        assertFalse(call(200, "GET", "/api/me", null, admin).has("avatarUrl"));
        assertEquals(List.of("user.avatar_changed " + bobId + " " + bobId + " {}"), audit());

        // served: the versioned URL is cached for good, others revalidate
        HttpResponse<byte[]> got = send("GET", url, null, null);
        assertEquals(200, got.statusCode());
        assertEquals("image/jpeg", got.headers().firstValue("Content-Type").orElse(""));
        assertEquals("nosniff", got.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("public, max-age=31536000, immutable", got.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(java.util.Arrays.equals(Files.readAllBytes(file), got.body()));
        HttpResponse<byte[]> unversioned = send("GET", "/avatars/" + bobId + ".jpg", null, null);
        assertEquals(200, unversioned.statusCode());
        assertEquals("no-cache", unversioned.headers().firstValue("Cache-Control").orElse(""));
        HttpResponse<byte[]> head = send("HEAD", url, null, null);
        assertEquals(200, head.statusCode());
        assertEquals(0, head.body().length);

        // a new picture is a new URL; the old one isn't cached for good any more
        clock.advance(5000);
        String second = putAvatar(200, png(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB)), bob)
                .get("avatarUrl").getAsString();
        assertNotEquals(url, second);
        assertEquals("/avatars/" + bobId + ".jpg?v=" + clock.millis(), second);
        assertEquals("no-cache", send("GET", url, null, null).headers().firstValue("Cache-Control").orElse(""));
        BufferedImage black = ImageIO.read(new ByteArrayInputStream(send("GET", second, null, null).body()));
        assertEquals(256, black.getWidth());
        assertTrue((black.getRGB(128, 128) & 0xFF) < 20, "the new picture is served");
    }

    @Test
    void uploadChecks() throws Exception {
        // not a PNG at all
        assertError("bad_image", putAvatar(422, "hello".getBytes(StandardCharsets.UTF_8), bob));
        // a PNG header with nothing decodable after it
        byte[] broken = png(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB));
        byte[] truncated = java.util.Arrays.copyOf(broken, 40);
        if (hasFfmpeg()) {
            assertError("bad_image", putAvatar(422, truncated, bob));
        }
        // not square
        assertError("not_square", putAvatar(422, png(new BufferedImage(80, 50, BufferedImage.TYPE_INT_RGB)), bob));
        // too many pixels
        byte[] huge = java.util.Arrays.copyOf(broken, broken.length);
        writeInt(huge, 16, 5000);
        writeInt(huge, 20, 5000);
        assertError("bad_image", putAvatar(422, huge, bob));
        // too big
        assertEquals(413, send("PUT", "/api/me/avatar", new byte[(int) Avatars.MAX_BYTES + 1], bob).statusCode());
        // none of it stored
        assertFalse(call(200, "GET", "/api/me", null, bob).has("avatarUrl"));
        assertFalse(Files.exists(avatarDir.resolve(bobId + ".jpg")));
        assertEquals(List.of(), audit());
        try (var s = Files.list(dir.resolve("data").resolve("tmp"))) {
            assertEquals(0, s.count());
        }
    }

    @Test
    void guestsAndAnonymousVisitorsCantSetOne() throws Exception {
        byte[] picture = png(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB));
        assertError("not_authenticated", putAvatar(401, picture, null));
        assertEquals(401, send("DELETE", "/api/me/avatar", null, null).statusCode());
        HttpResponse<byte[]> guest = send("POST", "/api/me/guest", null, null);
        assertEquals(201, guest.statusCode(), text(guest));
        String gid = cookie(guest);
        assertError("not_authenticated", putAvatar(401, picture, gid));
        assertEquals(401, send("DELETE", "/api/me/avatar", null, gid).statusCode());
        // a write from another site is refused before anything else
        HttpRequest foreign = HttpRequest.newBuilder(URI.create(base() + "/api/me/avatar"))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(picture)).header("Origin", "https://evil.example")
                .header("Cookie", bob).build();
        assertEquals(403, http.send(foreign, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void removeOwnAndAsAdmin() throws Exception {
        assumeTrue(hasFfmpeg(), "ffmpeg");
        byte[] picture = png(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB));
        String url = putAvatar(200, picture, bob).get("avatarUrl").getAsString();
        assertEquals(204, send("DELETE", "/api/me/avatar", null, bob).statusCode());
        assertFalse(Files.exists(avatarDir.resolve(bobId + ".jpg")));
        assertFalse(call(200, "GET", "/api/me", null, bob).has("avatarUrl"));
        assertEquals(404, send("GET", url, null, null).statusCode());
        assertNull(version(bobId));
        // again: nothing to remove, nothing audited
        assertEquals(204, send("DELETE", "/api/me/avatar", null, bob).statusCode());
        assertEquals(List.of("user.avatar_changed " + bobId + " " + bobId + " {}",
                "user.avatar_changed " + bobId + " " + bobId + " {\"removed\":true}"), audit());

        // an admin removes it
        putAvatar(200, picture, bob);
        assertEquals(403, send("DELETE", "/api/admin/users/" + bobId + "/avatar", null, bob).statusCode());
        assertEquals(401, send("DELETE", "/api/admin/users/" + bobId + "/avatar", null, null).statusCode());
        assertNotNull(version(bobId));
        assertEquals(204, send("DELETE", "/api/admin/users/" + bobId + "/avatar", null, admin).statusCode());
        assertNull(version(bobId));
        assertFalse(Files.exists(avatarDir.resolve(bobId + ".jpg")));
        List<String> rows = audit();
        assertEquals("user.avatar_removed " + adminId + " " + bobId + " {}", rows.get(rows.size() - 1));
        assertEquals(404, send("DELETE", "/api/admin/users/" + UuidV7.newId() + "/avatar", null, admin).statusCode());
        assertEquals(404, send("DELETE", "/api/admin/users/nope/avatar", null, admin).statusCode());
    }

    @Test
    void adminChangesSomeonesPicture() throws Exception {
        assumeTrue(hasFfmpeg(), "ffmpeg");
        java.util.List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        avatars.onChange(told::add);
        String path = "/api/admin/users/" + bobId + "/avatar";
        byte[] picture = png(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB));
        // only with admin.users
        assertEquals(403, send("PUT", path, picture, bob).statusCode());
        assertEquals(401, send("PUT", path, picture, null).statusCode());
        assertNull(version(bobId));
        assertError("user_not_found", body(sendExpect(404, "PUT", "/api/admin/users/" + UuidV7.newId() + "/avatar",
                picture, admin)));
        assertError("user_not_found", body(sendExpect(404, "PUT", "/api/admin/users/nope/avatar", picture, admin)));
        // the same checks as the user's own upload
        assertError("bad_image", body(sendExpect(422, "PUT", path, "hello".getBytes(StandardCharsets.UTF_8), admin)));
        assertError("not_square", body(sendExpect(422, "PUT", path,
                png(new BufferedImage(80, 50, BufferedImage.TYPE_INT_RGB)), admin)));
        assertEquals(413, send("PUT", path, new byte[(int) Avatars.MAX_BYTES + 1], admin).statusCode());
        assertEquals(List.of(), audit());
        assertEquals(List.of(), told);

        // bob's picture, set by the admin: the admin's own stays unset
        String url = body(sendExpect(200, "PUT", path, picture, admin)).get("avatarUrl").getAsString();
        assertEquals("/avatars/" + bobId + ".jpg?v=" + clock.millis(), url);
        BufferedImage stored = ImageIO.read(avatarDir.resolve(bobId + ".jpg").toFile());
        assertEquals(256, stored.getWidth());
        assertEquals(url, call(200, "GET", "/api/me", null, bob).get("avatarUrl").getAsString());
        assertFalse(call(200, "GET", "/api/me", null, admin).has("avatarUrl"));
        assertFalse(Files.exists(avatarDir.resolve(adminId + ".jpg")));
        assertEquals(List.of(bobId), told);
        // audited with the admin as actor and bob as target, no image
        assertEquals(List.of("user.avatar_changed " + adminId + " " + bobId + " {}"), audit());
        // the admin's user list and user page carry it
        assertEquals(url, call(200, "GET", "/api/admin/users/" + bobId, null, admin).get("avatarUrl").getAsString());
        assertFalse(call(200, "GET", "/api/admin/users/" + adminId, null, admin).has("avatarUrl"));
        boolean listed = false;
        for (var u : call(200, "GET", "/api/admin/users", null, admin).getAsJsonArray("items")) {
            JsonObject o = u.getAsJsonObject();
            if (o.get("id").getAsString().equals(bobId)) {
                listed = true;
                assertEquals(url, o.get("avatarUrl").getAsString());
            } else {
                assertFalse(o.has("avatarUrl"));
            }
        }
        assertTrue(listed);
        try (var s = Files.list(dir.resolve("data").resolve("tmp"))) {
            assertEquals(0, s.count());
        }
        // and removes it again
        assertEquals(204, send("DELETE", path, null, admin).statusCode());
        assertFalse(call(200, "GET", "/api/admin/users/" + bobId, null, admin).has("avatarUrl"));
        assertEquals(List.of(bobId, bobId), told);
    }

    @Test
    void servingRefusesBadIds() throws Exception {
        assumeTrue(hasFfmpeg(), "ffmpeg");
        putAvatar(200, png(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB)), bob);
        Files.writeString(dir.resolve("data").resolve("secret.txt"), "secret");
        assertEquals(200, send("GET", "/avatars/" + bobId + ".jpg", null, null).statusCode());
        // no picture
        assertEquals(404, send("GET", "/avatars/" + adminId + ".jpg", null, null).statusCode());
        for (String path : List.of("/avatars/nope.jpg", "/avatars/" + bobId + ".png", "/avatars/" + bobId,
                "/avatars/" + bobId.toUpperCase(java.util.Locale.ROOT) + ".jpg", "/avatars/.." + bobId + ".jpg",
                "/avatars/..%2Fsecret.txt", "/avatars/%2E%2E/secret.txt", "/avatars/" + bobId + ".jpg/x",
                "/avatars/" + UuidV7.newId() + ".jpg")) {
            HttpResponse<byte[]> r = send("GET", path, null, null);
            assertTrue(r.statusCode() == 404 || r.statusCode() == 400, path + " " + r.statusCode());
            assertFalse(new String(r.body(), StandardCharsets.ISO_8859_1).contains("secret"), path);
        }
        // only GET and HEAD
        int post = send("POST", "/avatars/" + bobId + ".jpg", new byte[0], bob).statusCode();
        assertTrue(post == 404 || post == 405, "POST " + post);
    }

    // ------------------------------------------------------------------ helpers

    private String base() {
        return "http://127.0.0.1:" + server.port();
    }

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private HttpResponse<byte[]> send(String method, String path, byte[] body, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Origin", PUBLIC_BASE_URL);
        if (body != null) {
            b.header("Content-Type", body.length > 0 && body[0] == '{' ? "application/json" : "image/png");
        }
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertFalse(text(r).contains("127.0.0.1"), "no IP in responses");
        return r;
    }

    private JsonObject call(int status, String method, String path, String jsonBody, String cookie) throws Exception {
        HttpResponse<byte[]> r = send(method, path, jsonBody == null ? null : json(jsonBody), cookie);
        assertEquals(status, r.statusCode(), method + " " + path + ": " + text(r));
        return body(r);
    }

    private HttpResponse<byte[]> sendExpect(int status, String method, String path, byte[] body, String cookie)
            throws Exception {
        HttpResponse<byte[]> r = send(method, path, body, cookie);
        assertEquals(status, r.statusCode(), method + " " + path + ": " + text(r));
        return r;
    }

    private JsonObject putAvatar(int status, byte[] png, String cookie) throws Exception {
        HttpResponse<byte[]> r = send("PUT", "/api/me/avatar", png, cookie);
        assertEquals(status, r.statusCode(), text(r));
        return body(r);
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    private static JsonObject body(HttpResponse<byte[]> r) {
        return JsonParser.parseString(text(r)).getAsJsonObject();
    }

    private static String cookie(HttpResponse<byte[]> r) {
        for (String c : r.headers().allValues("Set-Cookie")) {
            if (c.startsWith(ActorResolver.SESSION_COOKIE + "=") || c.startsWith(ActorResolver.GUEST_COOKIE + "=")) {
                return c.substring(0, c.indexOf(';'));
            }
        }
        throw new AssertionError("no cookie: " + r.headers().map());
    }

    private static void assertError(String code, JsonObject body) {
        assertEquals(code, body.getAsJsonObject("error").get("code").getAsString(), body.toString());
    }

    private static void assertNear(int expected, int actual, String what) {
        assertTrue(Math.abs(expected - actual) <= 6, what + ": " + actual);
    }

    private static byte[] png(BufferedImage img) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static void writeInt(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24);
        b[at + 1] = (byte) (v >>> 16);
        b[at + 2] = (byte) (v >>> 8);
        b[at + 3] = (byte) v;
    }

    private Long version(String userId) throws Exception {
        return database.read(c -> Avatars.version(c, userId));
    }

    /** The avatar audit rows: {@code action actor target details}. */
    private List<String> audit() throws Exception {
        return database.read(c -> {
            List<String> out = new ArrayList<>();
            try (var ps = c.prepareStatement("SELECT action, actor_user_id, target, details_json FROM audit_log"
                    + " WHERE action LIKE 'user.avatar%' ORDER BY at, id");
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3) + " " + rs.getString(4));
                }
            }
            return out;
        });
    }
}
