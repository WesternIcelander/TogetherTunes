package io.siggi.togethertunes.library;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.DataDir;
import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.rooms.GuestMediaAccess;
import io.siggi.togethertunes.secrets.SecretCipher;
import io.siggi.togethertunes.settings.Settings;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Signed media URLs ({@link MediaApi#mediaUrls}, {@link MediaUrlSigner}): issuing them, serving
 * with them, every way they stop working, and that {@code sig} is never logged.
 */
class MediaUrlsTest {
    @TempDir
    Path dir;

    private static final long T0 = 1_800_000_000_000L;

    private Database db;
    private WebServer server;
    private Router router;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final TestClock clock = new TestClock(T0);
    private Sessions sessions;
    private String aliceId;
    private String alice;
    private String aliceSession;
    private Path media;

    /** Every log record (System.Logger → java.util.logging), formatted. */
    private final StringBuffer logged = new StringBuffer();
    private final java.util.logging.Handler logCapture = new java.util.logging.Handler() {
        final java.util.logging.SimpleFormatter f = new java.util.logging.SimpleFormatter();

        @Override
        public void publish(java.util.logging.LogRecord r) {
            logged.append(f.format(r)).append('\n');
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
    private final ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
    private PrintStream originalErr;
    private PrintStream originalOut;

    @BeforeEach
    void setUp() throws Exception {
        originalErr = System.err;
        originalOut = System.out;
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
        java.util.logging.Logger.getLogger("").addHandler(logCapture);
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL",
                "https://tunes.example"), 4, dir).load(null).config();
        db = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        Settings settings = new Settings(db, config);
        router = new Router(new ActorResolver(db, settings, clock, false).hook());
        SecretCipher secrets = new SecretCipher(new byte[32]);
        MediaApi api = new MediaApi(db, DataDir.create(dir.resolve("data")), GuestMediaAccess.USERS_ONLY, clock,
                MediaUrlSigner.fromServerKey(secrets));
        api.register(router);
        server = WebServer.start("127.0.0.1", 0, router, dir.toFile());
        media = dir.resolve("data").resolve("media");
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        sessions = new Sessions(db, clock);
        aliceId = accounts.createLocal("alice", null, "alice-password", false, null, "account.register").id();
        Sessions.Created created = sessions.create(aliceId, Actor.Via.BEARER, "test", null);
        alice = created.token();
        aliceSession = created.sessionId();
    }

    @AfterEach
    void tearDown() {
        java.util.logging.Logger.getLogger("").removeHandler(logCapture);
        System.setErr(originalErr);
        System.setOut(originalOut);
        server.close();
        db.close();
        http.close();
    }

    private HttpResponse<byte[]> call(String method, String path, String token, String range, String json)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) {
            b.header("Content-Type", "application/json");
        }
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (range != null) {
            b.header("Range", range);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return call("GET", path, null, null, null);
    }

    private static JsonObject json(HttpResponse<byte[]> r) {
        return JsonParser.parseString(new String(r.body(), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String code(HttpResponse<byte[]> r) {
        return json(r).getAsJsonObject("error").get("code").getAsString();
    }

    private String item(String kind, int version) throws Exception {
        String id = UuidV7.newId();
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO items (id, kind, title, source,"
                    + " added_by_user_id, added_at, status, output_profile, last_referenced_at, media_version)"
                    + " VALUES (?, ?, 'Song', 'upload', ?, 3, 'ready', '720p30', 1, ?)")) {
                ps.setString(1, id);
                ps.setString(2, kind);
                ps.setString(3, aliceId);
                ps.setInt(4, version);
                ps.executeUpdate();
            }
            return null;
        });
        return id;
    }

    private byte[] write(String itemId, int version, String file, int size) throws Exception {
        byte[] content = new byte[size];
        for (int i = 0; i < size; i++) {
            content[i] = (byte) (i * 7 + file.length() + version);
        }
        Path itemDir = media.resolve(itemId);
        Path target = (version == 0 ? itemDir : itemDir.resolve("v" + version)).resolve(file);
        Files.createDirectories(target.getParent());
        Files.write(target, content);
        return content;
    }

    private JsonObject sign(String itemId, String body) throws Exception {
        HttpResponse<byte[]> r = call("POST", "/api/items/" + itemId + "/media-urls", alice, null, body);
        assertEquals(200, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
        return json(r);
    }

    private static String sigOf(String url) {
        return url.substring(url.indexOf("?sig=") + 5);
    }

    private void sql(String statement, Object... args) throws Exception {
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

    @Test
    void signedUrlsServeTheVersionWithRangeAndNoHeaders() throws Exception {
        String video = item("video", 2);
        byte[] mezz = write(video, 2, "mezz.mp4", 30_000);
        byte[] audio = write(video, 2, "audio.m4a", 20_000);
        write(video, 2, "cover.jpg", 1_000);
        write(video, 1, "audio.m4a", 10_000); // an older version: not covered

        JsonObject out = sign(video, null);
        assertEquals(T0 + MediaApi.SIGNED_TTL_DEFAULT * 1000L, out.get("expiresAt").getAsLong());
        assertEquals(2, out.get("mediaVersion").getAsInt());
        JsonObject files = out.getAsJsonObject("files");
        // the cover's thumbnail is listed with the cover (made on first request)
        assertEquals(java.util.Set.of("audio.m4a", "mezz.mp4", "cover.jpg", "cover-thumb.jpg"), files.keySet());
        String mezzUrl = files.get("mezz.mp4").getAsString();
        assertTrue(mezzUrl.startsWith("/media/" + video + "/v/2/mezz.mp4?sig="), mezzUrl);

        HttpResponse<byte[]> r = get(mezzUrl);
        assertEquals(200, r.statusCode());
        assertEquals("video/mp4", r.headers().firstValue("Content-Type").orElse(null));
        assertEquals(MediaApi.IMMUTABLE, r.headers().firstValue("Cache-Control").orElse(null));
        assertArrayEquals(mezz, r.body());

        HttpResponse<byte[]> part = call("GET", files.get("audio.m4a").getAsString(), null, "bytes=100-199", null);
        assertEquals(206, part.statusCode());
        assertEquals("bytes 100-199/20000", part.headers().firstValue("Content-Range").orElse(null));
        assertArrayEquals(Arrays.copyOfRange(audio, 100, 200), part.body());

        assertEquals(200, call("HEAD", mezzUrl, null, null, null).statusCode());

        // one sig covers every file of the version, existing or not (missing → 404)
        String sig = sigOf(mezzUrl);
        assertEquals(404, get("/media/" + video + "/v/2/audio-only.m4a?sig=" + sig).statusCode());

        // other versions, the unversioned URL and other items aren't covered
        assertEquals(403, get("/media/" + video + "/v/1/audio.m4a?sig=" + sig).statusCode());
        assertEquals(403, get("/media/" + video + "/audio.m4a?sig=" + sig).statusCode());
        String other = item("audio", 2);
        write(other, 2, "audio.m4a", 1_000);
        HttpResponse<byte[]> refused = get("/media/" + other + "/v/2/audio.m4a?sig=" + sig);
        assertEquals(403, refused.statusCode());
        assertEquals("forbidden", code(refused));
        assertEquals("You don't have access to this item.",
                json(refused).getAsJsonObject("error").get("message").getAsString());

        // without sig, an anonymous request is refused as before
        assertEquals(403, get("/media/" + video + "/v/2/audio.m4a").statusCode());
    }

    @Test
    void theOriginalOfAnAudioUploadIsListedWhenServed() throws Exception {
        String song = item("audio", 0);
        sql("UPDATE items SET original_file = 'original.flac' WHERE id = ?", song);
        write(song, 0, "audio.m4a", 2_000);
        byte[] original = write(song, 0, "original.flac", 3_000);
        JsonObject files = sign(song, "{}").getAsJsonObject("files");
        assertEquals(java.util.Set.of("audio.m4a", "original"), files.keySet());
        HttpResponse<byte[]> r = get(files.get("original").getAsString());
        assertEquals(200, r.statusCode());
        assertArrayEquals(original, r.body());
    }

    @Test
    void tamperedSigsAreRefused() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        String url = sign(song, null).getAsJsonObject("files").get("audio.m4a").getAsString();
        String sig = sigOf(url);
        String base = "/media/" + song + "/v/0/audio.m4a?sig=";
        assertEquals(200, get(base + sig).statusCode());

        byte[] raw = Base64.getUrlDecoder().decode(sig);
        for (int index : new int[] {0, 3, 12, raw.length - 1}) {
            byte[] t = raw.clone();
            t[index] ^= 1;
            assertEquals(403, get(base + Base64.getUrlEncoder().withoutPadding().encodeToString(t)).statusCode(),
                    "byte " + index);
        }
        // a later expiry without a new MAC
        byte[] later = raw.clone();
        later[8]++;
        assertEquals(403, get(base + Base64.getUrlEncoder().withoutPadding().encodeToString(later)).statusCode());
        assertEquals(403, get(base + sig.substring(1)).statusCode());
        assertEquals(403, get(base + sig + "A").statusCode());
        assertEquals(403, get(base).statusCode());
        assertEquals(403, get(base + "not*base64").statusCode());
        // a sig made with another key (another server)
        MediaUrlSigner foreign = MediaUrlSigner.random();
        assertEquals(403, get(base + foreign.sign(aliceSession, song, 0, T0 + 60_000)).statusCode());
        // a sig decides alone: a valid bearer token doesn't rescue a bad one
        assertEquals(403, call("GET", base + sig.substring(1), alice, null, null).statusCode());
    }

    @Test
    void expiryIsExclusive() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        JsonObject out = sign(song, "{\"ttlSeconds\":60}");
        long expiresAt = out.get("expiresAt").getAsLong();
        assertEquals(T0 + 60_000, expiresAt);
        String url = out.getAsJsonObject("files").get("audio.m4a").getAsString();
        clock.set(expiresAt - 1);
        assertEquals(200, get(url).statusCode());
        clock.set(expiresAt);
        assertEquals(403, get(url).statusCode());
    }

    @Test
    void revokedOrExpiredSessionsAndDisabledOrDeletedUsersEndIt() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        String url = sign(song, null).getAsJsonObject("files").get("audio.m4a").getAsString();
        assertEquals(200, get(url).statusCode());

        sql("UPDATE users SET disabled = 1 WHERE id = ?", aliceId);
        assertEquals(403, get(url).statusCode());
        sql("UPDATE users SET disabled = 0 WHERE id = ?", aliceId);
        assertEquals(200, get(url).statusCode());

        // a deleted account (its tombstone row; its user has lost access to everything)
        sql("UPDATE users SET deleted_at = 5 WHERE id = ?", aliceId);
        assertEquals(403, get(url).statusCode());
        sql("UPDATE users SET deleted_at = NULL WHERE id = ?", aliceId);
        assertEquals(200, get(url).statusCode());

        // the session expired (30 days unused) while the URL hasn't
        sql("UPDATE sessions SET expires_at = ? WHERE id = ?", T0, aliceSession);
        assertEquals(403, get(url).statusCode());
        sql("UPDATE sessions SET expires_at = ? WHERE id = ?", T0 + Sessions.LIFETIME_MS, aliceSession);
        assertEquals(200, get(url).statusCode());

        assertTrue(sessions.revoke(aliceId, aliceSession));
        assertEquals(403, get(url).statusCode());
    }

    @Test
    void ttlBoundsAndBody() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        assertEquals(T0 + 86_400_000L, sign(song, "{\"ttlSeconds\":86400}").get("expiresAt").getAsLong());
        assertEquals(T0 + 60_000L, sign(song, "{\"ttlSeconds\":60}").get("expiresAt").getAsLong());
        assertEquals(T0 + MediaApi.SIGNED_TTL_DEFAULT * 1000L,
                sign(song, "{\"ttlSeconds\":null}").get("expiresAt").getAsLong());
        for (String bad : new String[] {"{\"ttlSeconds\":59}", "{\"ttlSeconds\":86401}", "{\"ttlSeconds\":90.5}",
                "{\"ttlSeconds\":\"600\"}", "{\"ttlSeconds\":-1}"}) {
            HttpResponse<byte[]> r = call("POST", "/api/items/" + song + "/media-urls", alice, null, bad);
            assertEquals(400, r.statusCode(), bad);
            assertEquals("invalid_ttl", code(r), bad);
        }
        HttpResponse<byte[]> unknown = call("POST", "/api/items/" + song + "/media-urls", alice, null, "{\"x\":1}");
        assertEquals("unknown_field", code(unknown));
    }

    @Test
    void whoMayAskAndForWhat() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        HttpResponse<byte[]> anon = call("POST", "/api/items/" + song + "/media-urls", null, null, null);
        assertEquals(401, anon.statusCode());
        assertEquals("not_authenticated", code(anon));
        assertEquals("item_not_found",
                code(call("POST", "/api/items/" + UuidV7.newId() + "/media-urls", alice, null, null)));
        assertEquals("item_not_found", code(call("POST", "/api/items/nope/media-urls", alice, null, null)));
        sql("UPDATE items SET status = 'processing' WHERE id = ?", song);
        HttpResponse<byte[]> busy = call("POST", "/api/items/" + song + "/media-urls", alice, null, null);
        assertEquals(409, busy.statusCode());
        assertEquals("item_not_ready", code(busy));
        // a cookie session may ask too (the CSRF hook isn't installed in this router)
        Sessions.Created cookie = sessions.create(aliceId, Actor.Via.COOKIE, "test", null);
        sql("UPDATE items SET status = 'ready' WHERE id = ?", song);
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/items/"
                + song + "/media-urls")).header("Cookie", "sid=" + cookie.token())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<byte[]> r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String url = json(r).getAsJsonObject("files").get("audio.m4a").getAsString();
        assertEquals(200, get(url).statusCode());
        // signing out of the cookie session ends its URLs, not the bearer session's
        assertTrue(sessions.revoke(aliceId, cookie.sessionId()));
        assertEquals(403, get(url).statusCode());
    }

    @Test
    void signerRoundTripAndKeyDerivation() {
        byte[] serverKey = new byte[32];
        SecretCipher secrets = new SecretCipher(serverKey);
        byte[] derived = secrets.deriveKey(MediaUrlSigner.LABEL);
        assertEquals(32, derived.length);
        assertFalse(Arrays.equals(serverKey, derived));
        assertFalse(Arrays.equals(derived, secrets.deriveKey("something-else")));
        MediaUrlSigner signer = MediaUrlSigner.fromServerKey(secrets);
        String session = UuidV7.newId();
        String item = UuidV7.newId();
        String sig = signer.sign(session, item, 3, 1000);
        assertEquals(76, sig.length());
        MediaUrlSigner.Signed ok = signer.verify(sig, item, 3, 999);
        assertEquals(new MediaUrlSigner.Signed(session, 1000), ok);
        assertNull(signer.verify(sig, item, 3, 1000));
        assertNull(signer.verify(sig, item, 4, 999));
        assertNull(signer.verify(sig, UuidV7.newId(), 3, 999));
        assertNull(signer.verify(null, item, 3, 999));
        assertNotEquals(sig, signer.sign(session, item, 3, 1001));
    }

    @Test
    void sigIsNeverLogged() throws Exception {
        String song = item("audio", 0);
        write(song, 0, "audio.m4a", 2_000);
        String url = sign(song, null).getAsJsonObject("files").get("audio.m4a").getAsString();
        String sig = sigOf(url);
        assertEquals(200, get(url).statusCode());
        assertEquals(403, get("/media/" + UuidV7.newId() + "/v/0/audio.m4a?sig=" + sig).statusCode());
        // a handler that fails: the router logs the request, without its query
        router.get("/boom/{x}", (request, response) -> {
            throw new IllegalStateException("boom");
        });
        assertEquals(500, get("/boom/1?sig=" + sig).statusCode());
        String output = logged + capturedErr.toString(StandardCharsets.UTF_8)
                + capturedOut.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("/boom/1"), output);
        assertFalse(output.contains(sig), output);
        assertFalse(output.contains(sig.substring(0, 20)), output);
    }
}
