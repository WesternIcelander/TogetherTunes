package io.siggi.togethertunes.library;

import io.siggi.togethertunes.youtube.FakeYtSucks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.TestUploads;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.WebServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code POST /api/imports/youtube} with {@code Accept: application/x-ndjson}: the lookup's stages
 * arrive as JSON lines while a slow fake YouTube service looks the video up, then the result; a known item and errors
 * before the lookup answer as plain JSON; a lookup that fails ends the stream with an error line.
 */
class YoutubeImportsApiTest {
    private static final String ID = "jNQXAC9IVRw";

    @TempDir
    Path dir;

    private Database db;
    private WebServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private String token;
    private String aliceId;
    private Playlists playlists;
    private FakeYtSucks fake;
    private YoutubeImports youtube;

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeYtSucks();
        fake.stages = List.of("[youtube] Extracting URL: https://www.youtube.com/watch?v=" + ID,
                "[youtube] " + ID + ": Downloading webpage", "[info] " + ID + ": Downloading 1 format(s): 18");
        fake.infoDelayMs = 600;
        fake.anyVideo = true; // a resolved link's video
        fake.info(ID, "{\"id\":\"" + ID + "\",\"title\":\"Me at the zoo\",\"uploader\":\"jawed\",\"duration\":19,"
                + "\"live_status\":\"not_live\"}");
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL", "https://tunes.example"),
                4, dir).load(null).config();
        db = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        io.siggi.togethertunes.settings.Settings settings = new io.siggi.togethertunes.settings.Settings(db, config);
        Router router = new Router(new ActorResolver(db, settings, clock, false).hook());
        youtube = TestUploads.youtube(db, config, fake.service(), clock);
        playlists = new Playlists(db, youtube, clock);
        new YoutubeImportsApi(youtube, TestUploads.policy(new Permissions(db, settings), settings), playlists)
                .register(router);
        Accounts accounts0 = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        new io.siggi.togethertunes.auth.SessionsApi(new Sessions(db, clock), accounts0, false).register(router);
        server = WebServer.start("127.0.0.1", 0, router, dir.toFile());
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        aliceId = accounts.createLocal("alice", null, "alice-password", false, null, "account.register").id();
        token = new Sessions(db, clock).create(aliceId, Actor.Via.BEARER, "test", null).token();
    }

    @AfterEach
    void tearDown() {
        fake.close();
        server.close();
        db.close();
    }

    private HttpRequest post(String accept) {
        return post(accept, ",\"mediaType\":\"music_video\"");
    }

    private HttpRequest post(String accept, String extra) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/imports/youtube"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://youtu.be/" + ID + "\"" + extra + "}"))
                .build();
    }

    /** The lines of a streamed answer, each with the ms since the request was sent. */
    private record Line(JsonObject json, long atMs) {
    }

    private List<Line> stream(HttpResponse<java.io.InputStream> r, long sentNanos) throws Exception {
        List<Line> lines = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
            String l;
            while ((l = in.readLine()) != null) {
                lines.add(new Line(JsonParser.parseString(l).getAsJsonObject(), (System.nanoTime() - sentNanos) / 1_000_000));
            }
        }
        return lines;
    }

    @Test
    void stagesStreamWhileTheLookupRunsThenTheResult() throws Exception {
        long sent = System.nanoTime();
        HttpResponse<java.io.InputStream> r = http.send(post("application/x-ndjson, application/json"),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/x-ndjson"));
        assertEquals("no", r.headers().firstValue("X-Accel-Buffering").orElse(""));
        List<Line> lines = stream(r, sent);
        List<String> types = new ArrayList<>();
        for (Line l : lines) {
            types.add(l.json().get("type").getAsString() + (l.json().has("stage") ? ":" + l.json().get("stage").getAsString() : ""));
        }
        assertEquals(List.of("progress:contacting", "progress:page", "progress:formats", "result"), types);
        assertEquals("Reading the video page…", lines.get(1).json().get("text").getAsString());
        // the stages arrive long before the answer (the fake takes 0.6 s)
        assertTrue(lines.get(3).atMs() - lines.get(0).atMs() >= 400, lines.toString());
        JsonObject result = lines.get(3).json();
        assertFalse(result.get("cached").getAsBoolean());
        assertEquals("pending", result.get("status").getAsString());

        // known now: no lookup, plain JSON at once
        HttpResponse<String> again = http.send(post("application/x-ndjson"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, again.statusCode());
        assertTrue(again.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        assertEquals(result.get("itemId"), JsonParser.parseString(again.body()).getAsJsonObject().get("itemId"));
    }

    @Test
    void withoutTheAcceptHeaderTheAnswerIsPlainJson() throws Exception {
        HttpResponse<String> r = http.send(post("application/json"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("pending", JsonParser.parseString(r.body()).getAsJsonObject().get("status").getAsString());
    }

    /**
     * Classify on library add: without a media type the import still happens, then the answer is
     * 409 needs_classification with the item (in the stream: the error line carries it too).
     */
    @Test
    void anUncategorizedVideoForTheLibraryNeedsAType() throws Exception {
        HttpResponse<java.io.InputStream> r = http.send(post("application/x-ndjson", ""),
                HttpResponse.BodyHandlers.ofInputStream());
        List<Line> lines = stream(r, System.nanoTime());
        JsonObject last = lines.get(lines.size() - 1).json();
        assertEquals("error", last.get("type").getAsString(), lines.toString());
        assertEquals(409, last.get("status").getAsInt());
        JsonObject error = last.getAsJsonObject("error");
        assertEquals("needs_classification", error.get("code").getAsString());
        String itemId = error.get("itemId").getAsString();
        assertFalse(error.has("suggested"), "nothing in the metadata suggests a type");

        HttpResponse<String> plain = http.send(post("application/json", ""), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, plain.statusCode(), plain.body());
        assertEquals(itemId, JsonParser.parseString(plain.body()).getAsJsonObject().getAsJsonObject("error")
                .get("itemId").getAsString());
        // not for the library: no question
        HttpResponse<String> room = http.send(post("application/json", ",\"addToLibrary\":false"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, room.statusCode(), room.body());
        // a bad type is refused up front
        HttpResponse<String> bad = http.send(post("application/json", ",\"mediaType\":\"podcast\""),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, bad.statusCode(), bad.body());
        HttpResponse<String> ok = http.send(post("application/json", ",\"mediaType\":\"movie\""),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals("movie", db.read(c -> {
            try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT media_type FROM items WHERE id = ?")) {
                ps.setString(1, itemId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getString(1);
                }
            }
        }));
    }

    @Test
    void aFailedLookupEndsTheStreamWithAnErrorLine() throws Exception {
        fake.infoError(ID, "private", "[youtube] " + ID + ": Private video");
        HttpResponse<java.io.InputStream> r = http.send(post("application/x-ndjson"), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, r.statusCode());
        List<Line> lines = stream(r, System.nanoTime());
        JsonObject last = lines.get(lines.size() - 1).json();
        assertEquals("error", last.get("type").getAsString(), lines.toString());
        assertEquals(422, last.get("status").getAsInt());
        assertEquals("youtube_unavailable", last.getAsJsonObject("error").get("code").getAsString());
        assertEquals("YouTube didn't return this video: Private video",
                last.getAsJsonObject("error").get("message").getAsString());

        // an error before any lookup is the usual JSON error
        HttpRequest bad = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/imports/youtube"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .header("Accept", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://example.com/\"}")).build();
        HttpResponse<String> refused = http.send(bad, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, refused.statusCode());
        assertEquals("invalid_youtube_url",
                JsonParser.parseString(refused.body()).getAsJsonObject().getAsJsonObject("error").get("code").getAsString());
    }

    /** "Add from link": one call imports into the caller's library and into one of their playlists. */
    @Test
    void addFromLinkIntoAPlaylist() throws Exception {
        String mix = playlists.create(aliceId, "Mix", null).id();
        // checked before anything is imported (the fake service isn't asked)
        HttpResponse<String> missing = http.send(post("application/x-ndjson",
                ",\"mediaType\":\"music_video\",\"playlistId\":\"no-such\""), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode(), missing.body());
        assertEquals("playlist_not_found", code(missing));
        assertEquals(0, count("SELECT COUNT(*) FROM items"));
        HttpResponse<String> notLibrary = http.send(post("application/json",
                ",\"addToLibrary\":false,\"playlistId\":\"" + mix + "\""), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, notLibrary.statusCode(), notLibrary.body());
        assertEquals("invalid_add_to_library", code(notLibrary));
        HttpResponse<String> loose = http.send(post("application/json", ",\"beforeEntryId\":\"x\""),
                HttpResponse.BodyHandlers.ofString());
        assertEquals("invalid_before_entry_id", code(loose));
        assertEquals(0, count("SELECT COUNT(*) FROM items"));

        // with a type, through the lookup's stream: the result line carries the playlist entry
        HttpResponse<java.io.InputStream> r = http.send(post("application/x-ndjson",
                ",\"mediaType\":\"music_video\",\"playlistId\":\"" + mix + "\""), HttpResponse.BodyHandlers.ofInputStream());
        List<Line> lines = stream(r, System.nanoTime());
        JsonObject result = lines.get(lines.size() - 1).json();
        assertEquals("result", result.get("type").getAsString(), lines.toString());
        String itemId = result.get("itemId").getAsString();
        JsonObject entry = result.getAsJsonObject("entry");
        assertEquals(itemId, entry.getAsJsonObject("item").get("id").getAsString());
        assertEquals("music_video", entry.getAsJsonObject("item").get("mediaType").getAsString());
        assertEquals(List.of(entry.get("id").getAsString()),
                playlists.get(aliceId, mix).entries().stream().map(Playlists.Entry::id).toList());
        assertEquals("youtube", string("SELECT via FROM library_entries WHERE item_id = '" + itemId + "'"));

        // the known item again, before the first entry (plain JSON, no lookup)
        HttpResponse<String> again = http.send(post("application/x-ndjson", ",\"playlistId\":\"" + mix
                + "\",\"beforeEntryId\":\"" + entry.get("id").getAsString() + "\""), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, again.statusCode(), again.body());
        JsonObject second = JsonParser.parseString(again.body()).getAsJsonObject();
        String secondEntry = second.getAsJsonObject("entry").get("id").getAsString();
        assertEquals(List.of(secondEntry, entry.get("id").getAsString()),
                playlists.get(aliceId, mix).entries().stream().map(Playlists.Entry::id).toList());
        assertEquals(1, count("SELECT COUNT(*) FROM library_entries"));
        // an unknown beforeEntryId: the item stays in the library, the playlist is unchanged
        HttpResponse<String> badBefore = http.send(post("application/json", ",\"playlistId\":\"" + mix
                + "\",\"beforeEntryId\":\"nope\""), HttpResponse.BodyHandlers.ofString());
        assertEquals("before_entry_not_found", code(badBefore));
        assertEquals(2, playlists.get(aliceId, mix).entries().size());

        // into Liked Songs: once
        String likes = playlists.likes(aliceId).id();
        for (int i = 0; i < 2; i++) {
            HttpResponse<String> liked = http.send(post("application/json", ",\"playlistId\":\"" + likes + "\""),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, liked.statusCode(), liked.body());
        }
        assertEquals(1, playlists.likes(aliceId).entries().size());
        // someone else's playlist is not found
        String bobId = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock)
                .createLocal("bob", null, "bob-password", false, null, "account.register").id();
        assertEquals("playlist_not_found", code(http.send(post("application/json", ",\"playlistId\":\""
                + playlists.create(bobId, "x", null).id() + "\""), HttpResponse.BodyHandlers.ofString())));

        // an uncategorized video without a type: in neither the library nor the playlist
        db.write(c -> {
            c.createStatement().executeUpdate("UPDATE items SET media_type = 'uncategorized'");
            c.createStatement().executeUpdate("DELETE FROM playlist_entries");
            c.createStatement().executeUpdate("DELETE FROM library_entries");
            return null;
        });
        HttpResponse<String> untyped = http.send(post("application/json", ",\"playlistId\":\"" + mix + "\""),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(409, untyped.statusCode(), untyped.body());
        assertEquals("needs_classification", code(untyped));
        assertEquals(0, playlists.get(aliceId, mix).entries().size());
        assertEquals(0, count("SELECT COUNT(*) FROM library_entries"));
    }

    private static String code(HttpResponse<String> r) {
        return JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonObject("error").get("code").getAsString();
    }

    private long count(String sql) throws Exception {
        return db.read(c -> {
            try (java.sql.ResultSet rs = c.createStatement().executeQuery(sql)) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    private String string(String sql) throws Exception {
        return db.read(c -> {
            try (java.sql.ResultSet rs = c.createStatement().executeQuery(sql)) {
                rs.next();
                return rs.getString(1);
            }
        });
    }

    @Test
    void acceptHeaderParsing() {
        assertTrue(YoutubeImportsApi.wantsStages("application/x-ndjson"));
        assertTrue(YoutubeImportsApi.wantsStages("application/json;q=0.5, application/x-ndjson"));
        assertTrue(YoutubeImportsApi.wantsStages("Application/X-NDJSON; charset=utf-8"));
        assertFalse(YoutubeImportsApi.wantsStages(null));
        assertFalse(YoutubeImportsApi.wantsStages("application/json"));
        assertFalse(YoutubeImportsApi.wantsStages("*/*"));
    }

    /** Add from link with a link from another music service: resolved, then imported; the resolver's errors as JSON. */
    @Test
    void aMusicServiceLinkIsResolvedThenImported() throws Exception {
        try (FakeMvfinder fake = new FakeMvfinder()) {
            youtube.linkResolver(new MusicLinkResolver(() -> new MusicLinkResolver.Options(fake.url(), "X-Api-Key", "k",
                    io.siggi.togethertunes.settings.LinkPreference.SONG, false, 2), clock));
            java.util.function.Function<String, HttpRequest> req = url -> HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/api/imports/youtube"))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"" + url + "\",\"mediaType\":\"music_video\"}"))
                    .build();
            HttpResponse<String> ok = http.send(req.apply("https://open.spotify.com/track/6khnYqsyOTFq1SgpCi3Ucx"),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode(), ok.body());
            assertEquals("k", fake.seen.get(0).header("X-Api-Key"));
            String itemId = JsonParser.parseString(ok.body()).getAsJsonObject().get("itemId").getAsString();
            assertEquals(FakeMvfinder.SONG_ID, db.read(c -> {
                try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT youtube_id FROM items WHERE id = ?")) {
                    ps.setString(1, itemId);
                    try (java.sql.ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getString(1);
                    }
                }
            }));

            HttpResponse<String> album = http.send(req.apply("https://open.spotify.com/album/4m2880jivSbbyEGAKfITCa"),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(422, album.statusCode());
            assertTrue(album.body().contains("not_a_track"), album.body());

            fake.status = 500;
            HttpResponse<String> down = http.send(req.apply("https://tidal.com/track/251380837"),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, down.statusCode());
            assertTrue(down.body().contains("resolver_unavailable"), down.body());

            HttpResponse<String> limited = http.send(req.apply("https://tidal.com/track/251380838"),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(429, limited.statusCode(), limited.body());
            assertTrue(limited.body().contains("too_many_lookups"), limited.body());
            assertTrue(limited.headers().firstValue("Retry-After").isPresent());
            assertFalse(limited.body().contains("\"k\""));
        }
    }

    private HttpRequest postWith(String bearer, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/imports/youtube"))
                .header("Authorization", "Bearer " + bearer).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private String mediaTypeOf(String itemId) throws Exception {
        return string("SELECT media_type FROM items WHERE id = '" + itemId + "'");
    }

    /** {@code classifyLater: true}: an uncategorized video goes into the library as it is. */
    @Test
    void classifyLaterAddsAnUncategorizedVideoAsItIs() throws Exception {
        HttpResponse<String> r = http.send(post("application/json", ",\"classifyLater\":true"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        JsonObject out = JsonParser.parseString(r.body()).getAsJsonObject();
        String itemId = out.get("itemId").getAsString();
        assertEquals("Me at the zoo", out.get("title").getAsString());
        assertEquals("uncategorized", mediaTypeOf(itemId));
        assertEquals(1, count("SELECT COUNT(*) FROM library_entries WHERE item_id = '" + itemId + "'"));
        // a type given anyway wins (here: the item is in the library already, so nothing changes)
        HttpResponse<String> again = http.send(post("application/json", ",\"classifyLater\":false"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, again.statusCode(), again.body());
    }

    /**
     * An import token (docs/auth.md#import-tokens) adds to the library without asking for a type;
     * every other route refuses it; revoked, it is invalid.
     */
    @Test
    void anImportTokenAddsLinksAndNothingElse() throws Exception {
        HttpResponse<String> made = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api/me/import-tokens"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"Phone\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, made.statusCode(), made.body());
        JsonObject m = JsonParser.parseString(made.body()).getAsJsonObject();
        String importToken = m.get("token").getAsString();
        String tokenId = m.get("id").getAsString();

        HttpResponse<String> r = http.send(postWith(importToken, "{\"url\":\"https://youtu.be/" + ID + "\"}"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        JsonObject out = JsonParser.parseString(r.body()).getAsJsonObject();
        String itemId = out.get("itemId").getAsString();
        assertEquals("Me at the zoo", out.get("title").getAsString());
        assertEquals("uncategorized", mediaTypeOf(itemId));
        assertEquals(aliceId, string("SELECT user_id FROM library_entries WHERE item_id = '" + itemId + "'"));
        // always into the library
        HttpResponse<String> notLib = http.send(postWith(importToken,
                "{\"url\":\"https://youtu.be/" + ID + "\",\"addToLibrary\":false}"), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, notLib.statusCode(), notLib.body());
        assertEquals("invalid_add_to_library", code(notLib));
        // the route's own errors stay
        HttpResponse<String> badUrl = http.send(postWith(importToken, "{\"url\":\"https://example.com/x\"}"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, badUrl.statusCode(), badUrl.body());

        // refused on every other route, never a session
        HttpResponse<String> other = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api/me/import-tokens"))
                .header("Authorization", "Bearer " + importToken).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, other.statusCode(), other.body());
        assertEquals("token_not_allowed", code(other));

        // listed with its last use, no secret
        HttpResponse<String> list = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api/me/import-tokens"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, list.statusCode(), list.body());
        assertFalse(list.body().contains(importToken));
        JsonObject listed = JsonParser.parseString(list.body()).getAsJsonObject().getAsJsonArray("items").get(0)
                .getAsJsonObject();
        assertEquals("Phone", listed.get("name").getAsString());
        assertEquals(clock.millis(), listed.get("lastUsedAt").getAsLong());

        // revoked
        HttpResponse<String> del = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api/me/import-tokens/" + tokenId))
                .header("Authorization", "Bearer " + token).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(204, del.statusCode(), del.body());
        HttpResponse<String> gone = http.send(postWith(importToken, "{\"url\":\"https://youtu.be/" + ID + "\"}"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, gone.statusCode(), gone.body());
        assertEquals("invalid_token", code(gone));
    }
}
