package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.simplewebsocket.SimpleWebsocket;
import io.siggi.simplewebsocket.WebSocketConnector;
import io.siggi.simplewebsocket.WebSocketMessage;
import io.siggi.simplewebsocket.WebsocketHeaders;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.AdminApi;
import io.siggi.togethertunes.auth.AppLogin;
import io.siggi.togethertunes.auth.AppLoginApi;
import io.siggi.togethertunes.auth.AuthApi;
import io.siggi.togethertunes.auth.AuthRateLimits;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Guests;
import io.siggi.togethertunes.auth.IdentityTickets;
import io.siggi.togethertunes.auth.MeApi;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Roles;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.auth.SessionsApi;
import io.siggi.togethertunes.auth.SetupApi;
import io.siggi.togethertunes.auth.UserSettings;
import io.siggi.togethertunes.auth.UserSettingsApi;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.http.RateLimiter;
import io.siggi.togethertunes.http.StaticFiles;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.rooms.RoomSocket;
import io.siggi.togethertunes.settings.Settings;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The app login over HTTP ({@link AppLoginApi}, {@code docs/auth.md#app-login}), as {@link Main#router}
 * wires it: server info, the consent page's check and decision, the token endpoint, the token in use
 * (API and WebSocket), Settings → Sessions, sign-out, and the frame headers.
 */
class AppLoginApiTest {
    private static final String PUBLIC_BASE_URL = "https://tunes.example";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private static final String REDIRECT = "http://127.0.0.1:49152/callback";

    @TempDir
    Path dir;

    private StaticFiles staticFiles;
    private Database database;
    private WebServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(System.currentTimeMillis());
    private String admin; // sid cookie of the first account
    private String adminId;
    private String bob; // sid cookie of a second account

    @BeforeEach
    void setUp() throws Exception {
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL", PUBLIC_BASE_URL), 4, dir)
                .load(null).config();
        staticFiles = StaticFiles.fromClasspath(AppLoginApiTest.class.getClassLoader(), dir);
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
        IdentityTickets tickets = new IdentityTickets(clock);
        TestUploads.RoomsWiring roomsWiring = TestUploads.rooms(database, dir, config, settings,
                permissions, actors, tickets, clock);
        MeApi me = new MeApi(accounts, users, permissions, guests, settings, tickets);
        me.userSettings(new UserSettingsApi(new UserSettings(database, clock)));
        AuthApi auth = new AuthApi(accounts, sessions, settings, config.secureCookies(), limits);
        auth.appLogin(new AppLoginApi(new AppLogin(database, clock), accounts, me, config.publicBaseUrl(), "test"));
        server = WebServer.start("127.0.0.1", 0, Main.router(config, staticFiles, actors,
                new SetupApi(accounts, sessions, config.secureCookies(), limits),
                auth,
                new SessionsApi(sessions, accounts, config.secureCookies()),
                me,
                new AdminApi(database, accounts, users, new Roles(database), permissions, settings),
                TestUploads.providersApi(database, config, settings, accounts),
                io.siggi.togethertunes.auth.AdminActivityApi.create(database, guests, permissions, clock),
                TestUploads.api(database, dir, config, permissions, clock),
                TestUploads.youtubeApi(database, config, permissions, clock),
                TestUploads.libraryApi(database, config, permissions, clock),
                TestUploads.itemsApi(database, dir, permissions, clock),
                TestUploads.playlistsApi(database, config, permissions, clock),
                TestUploads.userLibrariesApi(database, config, permissions, clock),
                TestUploads.mediaApi(database, dir, io.siggi.togethertunes.rooms.GuestMediaAccess.USERS_ONLY),
                roomsWiring.api(), roomsWiring.socket()), dir.toFile());

        HttpResponse<String> created = send("POST", "/api/setup",
                "{\"username\":\"siggi\",\"password\":\"correct horse\"}", null);
        assertEquals(201, created.statusCode(), created.body());
        admin = cookie(created, "sid");
        adminId = json(created).getAsJsonObject("user").get("id").getAsString();
        call(200, "PATCH", "/api/admin/settings", "{\"registration.mode\":\"open\",\"guests.enabled\":true}", admin);
        HttpResponse<String> reg = send("POST", "/api/auth/register",
                "{\"username\":\"bob\",\"password\":\"bob-password\"}", null);
        assertEquals(201, reg.statusCode(), reg.body());
        bob = cookie(reg, "sid");
    }

    @AfterEach
    void tearDown() {
        server.close();
        staticFiles.close();
        database.close();
    }

    // ------------------------------------------------------------------ helpers

    private HttpResponse<String> send(String method, String path, String json, String cookie) throws Exception {
        return send(method, path, json, cookie, Map.of("Origin", PUBLIC_BASE_URL));
    }

    private HttpResponse<String> send(String method, String path, String body, String cookie,
                                      Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null && !headers.containsKey("Content-Type")) {
            b.header("Content-Type", "application/json");
        }
        headers.forEach(b::header);
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertFalse(r.body().contains("127.0.0.1:") && !r.body().contains("/callback"), "no IP: " + r.body());
        return r;
    }

    private JsonObject call(int status, String method, String path, String json, String cookie) throws Exception {
        HttpResponse<String> r = send(method, path, json, cookie);
        assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
        return json(r);
    }

    private static JsonObject json(HttpResponse<String> r) {
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private static String errorCode(HttpResponse<String> r) {
        return json(r).getAsJsonObject("error").get("code").getAsString();
    }

    private static String cookie(HttpResponse<String> r, String name) {
        for (String c : r.headers().allValues("Set-Cookie")) {
            if (c.startsWith(name + "=")) {
                return c.substring(0, c.indexOf(';'));
            }
        }
        return null;
    }

    private static Map<String, String> params() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("response_type", "code");
        p.put("client_id", "togethertunes-app");
        p.put("redirect_uri", REDIRECT);
        p.put("code_challenge", CHALLENGE);
        p.put("code_challenge_method", "S256");
        p.put("state", "st ate/1");
        p.put("device_name", "Siggi's iPhone");
        return p;
    }

    private static String query(Map<String, String> p) {
        StringJoiner j = new StringJoiner("&");
        p.forEach((k, v) -> j.add(k + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8)));
        return j.toString();
    }

    private static String authorizeJson(Map<String, String> p, String decision) {
        JsonObject o = new JsonObject();
        p.forEach(o::addProperty);
        o.addProperty("decision", decision);
        return o.toString();
    }

    /** Allows as {@code cookie} and returns the code from the redirect. */
    private String allow(String cookie) throws Exception {
        String redirect = call(200, "POST", "/api/oauth/authorize", authorizeJson(params(), "allow"), cookie)
                .get("redirect").getAsString();
        assertTrue(redirect.startsWith(REDIRECT + "?code="), redirect);
        assertTrue(redirect.endsWith("&state=st+ate%2F1"), redirect);
        String code = redirect.substring((REDIRECT + "?code=").length(), redirect.indexOf("&state="));
        return java.net.URLDecoder.decode(code, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> tokenForm(String code, String verifier) throws Exception {
        String form = "grant_type=authorization_code&code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT, StandardCharsets.UTF_8)
                + "&client_id=togethertunes-app&code_verifier=" + verifier;
        // A native app: no Origin, no cookies.
        return send("POST", "/api/oauth/token", form, null,
                Map.of("Content-Type", "application/x-www-form-urlencoded", "User-Agent", "TTApp/1.0"));
    }

    private HttpResponse<String> me(String token) throws Exception {
        return send("GET", "/api/me", null, null, Map.of("Authorization", "Bearer " + token));
    }

    /** The token no longer authenticates anything. */
    private void assertRevoked(String token) throws Exception {
        HttpResponse<String> r = me(token);
        assertEquals(401, r.statusCode(), r.body());
    }

    // ------------------------------------------------------------------ tests

    @Test
    void serverInfoNamesTheEndpoints() throws Exception {
        JsonObject info = json(send("GET", "/api/server-info", null, null, Map.of()));
        assertEquals("TogetherTunes", info.get("name").getAsString());
        assertEquals("test", info.get("version").getAsString());
        assertEquals(1, info.get("apiVersion").getAsInt());
        assertEquals(PUBLIC_BASE_URL, info.get("publicBaseUrl").getAsString());
        assertEquals(PUBLIC_BASE_URL + "/img/logo128.png", info.get("iconUrl").getAsString());
        JsonObject login = info.getAsJsonObject("appLogin");
        assertEquals(PUBLIC_BASE_URL + "/authorize", login.get("authorize").getAsString());
        assertEquals(PUBLIC_BASE_URL + "/api/oauth/token", login.get("token").getAsString());
        assertEquals("togethertunes", login.get("scheme").getAsString());
        assertEquals(30L * 24 * 3600, login.get("tokenIdleSeconds").getAsLong());
        assertEquals(PUBLIC_BASE_URL + "/api/oauth/device", login.get("deviceAuthorization").getAsString());
        // the icon is there
        assertEquals(200, send("GET", "/img/logo128.png", null, null, Map.of()).statusCode());
    }

    @Test
    void theCheckValidatesOnTheServerAndSaysWhoIsSignedIn() throws Exception {
        JsonObject anon = call(200, "GET", "/api/oauth/authorize-check?" + query(params()), null, null);
        assertFalse(anon.get("signedIn").getAsBoolean());
        assertFalse(anon.has("account"));
        assertEquals("Siggi's iPhone", anon.get("deviceName").getAsString());
        JsonObject signedIn = call(200, "GET", "/api/oauth/authorize-check?" + query(params()), null, admin);
        assertTrue(signedIn.get("signedIn").getAsBoolean());
        assertEquals(adminId, signedIn.getAsJsonObject("account").get("id").getAsString());
        assertEquals("siggi", signedIn.getAsJsonObject("account").get("username").getAsString());
        // a guest is not signed in
        String guest = cookie(send("POST", "/api/me/guest", null, null), "gid");
        assertNotNull(guest);
        assertFalse(call(200, "GET", "/api/oauth/authorize-check?" + query(params()), null, guest)
                .get("signedIn").getAsBoolean());

        Map<String, String> bad = params();
        bad.put("redirect_uri", "http://localhost:49152/callback");
        HttpResponse<String> r = send("GET", "/api/oauth/authorize-check?" + query(bad), null, admin);
        assertEquals(400, r.statusCode());
        assertEquals("invalid_redirect_uri", errorCode(r));
        assertNull(r.headers().firstValue("Location").orElse(null), "never a redirect");
        bad = params();
        bad.put("code_challenge_method", "plain");
        assertEquals("unsupported_challenge_method",
                errorCode(send("GET", "/api/oauth/authorize-check?" + query(bad), null, admin)));
        // the POST validates the same way, and never redirects
        HttpResponse<String> post = send("POST", "/api/oauth/authorize", authorizeJson(bad, "allow"), admin);
        assertEquals(400, post.statusCode());
        assertFalse(post.body().contains("redirect\""), post.body());
    }

    @Test
    void allowThenExchangeGivesAWorkingAppToken() throws Exception {
        String code = allow(admin);
        HttpResponse<String> r = tokenForm(code, VERIFIER);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        JsonObject body = json(r);
        assertEquals("Bearer", body.get("token_type").getAsString());
        assertEquals(30L * 24 * 3600, body.get("expires_in").getAsLong());
        String token = body.get("access_token").getAsString();
        // user is exactly GET /api/me's shape for that token
        JsonObject me = json(me(token));
        assertEquals(me, body.getAsJsonObject("user"));
        assertEquals("user", me.get("kind").getAsString());
        assertEquals(adminId, me.get("id").getAsString());

        // Settings -> Sessions lists it as an app login, labelled with the device name
        JsonObject app = null;
        for (JsonElement e : call(200, "GET", "/api/me/sessions", null, admin).getAsJsonArray("items")) {
            if (e.getAsJsonObject().has("app")) {
                app = e.getAsJsonObject();
            }
        }
        assertNotNull(app);
        assertEquals("bearer", app.get("kind").getAsString());
        assertTrue(app.get("app").getAsBoolean());
        assertEquals("Siggi's iPhone", app.get("label").getAsString());
        assertEquals("TTApp/1.0", app.get("userAgent").getAsString());

        // audited, with the device and the flow, never the token or code
        long audits = database.read(c -> {
            try (var ps = c.prepareStatement("SELECT details_json FROM audit_log WHERE action = 'app.authorized'");
                 var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                String details = rs.getString(1);
                assertTrue(details.contains("\"flow\":\"code\"") && details.contains("Siggi's iPhone"), details);
                assertFalse(details.contains(token) || details.contains(code), details);
                return 1L;
            }
        });
        assertEquals(1, audits);

        // the WebSocket accepts it with {type:"auth"}
        WebsocketHeaders headers = new WebsocketHeaders();
        try (SimpleWebsocket ws = new WebSocketConnector().connect(
                URI.create("ws://127.0.0.1:" + server.port() + RoomSocket.PATH), headers)) {
            assertTrue(ws.read().getText().startsWith("{\"type\":\"identity\""));
            ws.send(WebSocketMessage.create("{\"type\":\"auth\",\"token\":\"" + token + "\",\"rid\":1}"));
            boolean acked = false;
            String identity = null;
            for (int i = 0; i < 5 && (!acked || identity == null); i++) {
                String m = ws.read().getText();
                JsonObject o = JsonParser.parseString(m).getAsJsonObject();
                String type = o.get("type").getAsString();
                assertFalse(type.equals("error"), m);
                if (type.equals("ack")) {
                    acked = true;
                } else if (type.equals("identity")) {
                    identity = o.getAsJsonObject("actor").get("id").getAsString();
                }
            }
            assertTrue(acked);
            assertEquals(adminId, identity);
        }

        // Revoke ends it
        assertEquals(204, send("DELETE", "/api/me/sessions/" + app.get("id").getAsString(), null, admin).statusCode());
        assertRevoked(token);
    }

    @Test
    void jsonTokenRequestsWorkToo() throws Exception {
        String code = allow(bob);
        JsonObject req = new JsonObject();
        req.addProperty("grant_type", "authorization_code");
        req.addProperty("code", code);
        req.addProperty("redirect_uri", REDIRECT);
        req.addProperty("client_id", "togethertunes-app");
        req.addProperty("code_verifier", VERIFIER);
        HttpResponse<String> r = send("POST", "/api/oauth/token", req.toString(), null, Map.of());
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("bob", json(r).getAsJsonObject("user").get("username").getAsString());
    }

    @Test
    void tokenErrorsUseOAuthsShape() throws Exception {
        String code = allow(admin);
        HttpResponse<String> wrong = tokenForm(code, "x".repeat(43));
        assertEquals(400, wrong.statusCode());
        assertEquals("invalid_grant", json(wrong).get("error").getAsString());
        assertTrue(json(wrong).has("error_description"));
        assertEquals("no-store", wrong.headers().firstValue("Cache-Control").orElse(""));
        HttpResponse<String> grant = send("POST", "/api/oauth/token", "grant_type=password&username=a", null,
                Map.of("Content-Type", "application/x-www-form-urlencoded"));
        assertEquals("unsupported_grant_type", json(grant).get("error").getAsString());
        HttpResponse<String> none = send("POST", "/api/oauth/token", "code=x", null,
                Map.of("Content-Type", "application/x-www-form-urlencoded"));
        assertEquals("invalid_request", json(none).get("error").getAsString());
        HttpResponse<String> client = send("POST", "/api/oauth/token", "grant_type=authorization_code&code=" + code
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT, StandardCharsets.UTF_8) + "&client_id=evil&code_verifier="
                + VERIFIER, null, Map.of("Content-Type", "application/x-www-form-urlencoded"));
        assertEquals(401, client.statusCode());
        assertEquals("invalid_client", json(client).get("error").getAsString());

        // the right request still works once; a second use fails and revokes the first token
        HttpResponse<String> ok = tokenForm(code, VERIFIER);
        assertEquals(200, ok.statusCode(), ok.body());
        String token = json(ok).get("access_token").getAsString();
        assertEquals("user", json(me(token)).get("kind").getAsString());
        HttpResponse<String> again = tokenForm(code, VERIFIER);
        assertEquals(400, again.statusCode());
        assertEquals("invalid_grant", json(again).get("error").getAsString());
        assertRevoked(token);
    }

    @Test
    void denyRedirectsWithAccessDenied() throws Exception {
        String redirect = call(200, "POST", "/api/oauth/authorize", authorizeJson(params(), "deny"), admin)
                .get("redirect").getAsString();
        assertEquals(REDIRECT + "?error=access_denied&state=st+ate%2F1", redirect);
        Map<String, String> noState = params();
        noState.remove("state");
        noState.put("redirect_uri", "togethertunes://auth/callback");
        assertEquals("togethertunes://auth/callback?error=access_denied",
                call(200, "POST", "/api/oauth/authorize", authorizeJson(noState, "deny"), admin).get("redirect").getAsString());
        assertEquals("invalid_decision", errorCode(send("POST", "/api/oauth/authorize",
                authorizeJson(params(), "maybe"), admin)));
    }

    /** The apps read and change the same preferences (accent, hearts, logo) with their bearer token. */
    @Test
    void preferencesWorkWithABearerToken() throws Exception {
        String token = json(tokenForm(allow(admin), VERIFIER)).get("access_token").getAsString();
        Map<String, String> bearer = Map.of("Authorization", "Bearer " + token);
        HttpResponse<String> got = send("GET", "/api/me/settings", null, null, bearer);
        assertEquals(200, got.statusCode(), got.body());
        assertEquals("default", json(got).get("accent").getAsString());
        assertEquals("pink", json(got).get("heartLiked").getAsString());
        HttpResponse<String> patched = send("PATCH", "/api/me/settings",
                "{\"accent\":{\"mode\":\"simple\",\"h\":200,\"s\":70},\"logo\":\"flat\"}", null, bearer);
        assertEquals(200, patched.statusCode(), patched.body());
        assertEquals(json(patched), call(200, "GET", "/api/me/settings", null, admin), "the same preferences as the web page");
        HttpResponse<String> bad = send("PATCH", "/api/me/settings", "{\"logo\":\"round\"}", null, bearer);
        assertEquals(400, bad.statusCode());
        assertEquals("invalid_setting", errorCode(bad));
    }

    @Test
    void onlyAUsersCookieSessionWithTheRightOriginAuthorizes() throws Exception {
        String body = authorizeJson(params(), "allow");
        // anonymous and guests log in first
        HttpResponse<String> anon = send("POST", "/api/oauth/authorize", body, null);
        assertEquals(401, anon.statusCode());
        assertEquals("not_authenticated", errorCode(anon));
        String guest = cookie(send("POST", "/api/me/guest", null, null), "gid");
        assertEquals(401, send("POST", "/api/oauth/authorize", body, guest).statusCode());
        // a bearer token can't authorize another app
        String token = json(tokenForm(allow(admin), VERIFIER)).get("access_token").getAsString();
        HttpResponse<String> bearer = send("POST", "/api/oauth/authorize", body, null,
                Map.of("Authorization", "Bearer " + token));
        assertEquals(403, bearer.statusCode());
        assertEquals("cookie_session_required", errorCode(bearer));
        // CSRF: a cookie request needs the Origin, and it must be ours
        HttpResponse<String> noOrigin = send("POST", "/api/oauth/authorize", body, admin, Map.of());
        assertEquals(403, noOrigin.statusCode());
        assertEquals("origin_not_allowed", errorCode(noOrigin));
        HttpResponse<String> evil = send("POST", "/api/oauth/authorize", body, admin,
                Map.of("Origin", "https://evil.example"));
        assertEquals(403, evil.statusCode());
        assertEquals("origin_not_allowed", errorCode(evil));
    }

    @Test
    void aDisabledUsersCodeFails() throws Exception {
        String code = allow(bob);
        String bobId = call(200, "GET", "/api/me", null, bob).get("id").getAsString();
        call(200, "PATCH", "/api/admin/users/" + bobId, "{\"disabled\":true}", admin);
        HttpResponse<String> r = tokenForm(code, VERIFIER);
        assertEquals(400, r.statusCode());
        assertEquals("invalid_grant", json(r).get("error").getAsString());
    }

    @Test
    void logoutWithTheAppsTokenRevokesExactlyThatToken() throws Exception {
        String first = json(tokenForm(allow(admin), VERIFIER)).get("access_token").getAsString();
        String second = json(tokenForm(allow(admin), VERIFIER)).get("access_token").getAsString();
        HttpResponse<String> out = send("POST", "/api/auth/logout", null, null, Map.of("Authorization", "Bearer " + first));
        assertEquals(204, out.statusCode());
        assertRevoked(first);
        assertEquals("user", json(me(second)).get("kind").getAsString());
        assertEquals("user", call(200, "GET", "/api/me", null, admin).get("kind").getAsString(), "the browser stays in");
    }

    @Test
    void theAppDocumentAndTheLoginPagesCantBeFramed() throws Exception {
        for (String path : new String[] {"/", "/rooms/"}) {
            HttpResponse<String> r = send("GET", path, null, null, Map.of());
            assertEquals(200, r.statusCode(), path);
            assertEquals("frame-ancestors 'none'", r.headers().firstValue("Content-Security-Policy").orElse(""), path);
            assertEquals("DENY", r.headers().firstValue("X-Frame-Options").orElse(""), path);
            assertTrue(r.body().contains("src=\"/js/app.js\""), path);
        }
        // The consent and device code pages are standalone login pages (docs/ui.md#login-pages), same URLs.
        Map<String, String> pages = Map.of("/authorize?" + query(params()), "authorize", "/login", "login",
                "/link?code=BCDF-GHJK", "link", "/authorize.html", "authorize");
        for (Map.Entry<String, String> e : pages.entrySet()) {
            HttpResponse<String> r = send("GET", e.getKey(), null, null, Map.of());
            assertEquals(200, r.statusCode(), e.getKey());
            assertEquals("frame-ancestors 'none'", r.headers().firstValue("Content-Security-Policy").orElse(""), e.getKey());
            assertEquals("DENY", r.headers().firstValue("X-Frame-Options").orElse(""), e.getKey());
            assertTrue(r.body().contains("src=\"/js/login/auth/" + e.getValue() + ".js\""), e.getKey());
            assertFalse(r.body().contains("/js/app.js"), e.getKey());
        }
        // the test pages (which frame themselves) and other files are not the app document
        for (String path : new String[] {"/test/ws-auto.html", "/css/main.css"}) {
            HttpResponse<String> r = send("GET", path, null, null, Map.of());
            assertEquals(200, r.statusCode(), path);
            assertTrue(r.headers().firstValue("X-Frame-Options").isEmpty(), path);
        }
    }

    // ------------------------------------------------------------------ device code (RFC 8628)

    private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";

    private static final Map<String, String> FORM = Map.of("Content-Type", "application/x-www-form-urlencoded",
            "User-Agent", "TTApp/1.0");

    /** {@code POST /api/oauth/device} as an app (no Origin, no cookies). */
    private JsonObject deviceCode(String deviceName) throws Exception {
        HttpResponse<String> r = send("POST", "/api/oauth/device", "client_id=togethertunes-app&device_name="
                + URLEncoder.encode(deviceName, StandardCharsets.UTF_8), null, FORM);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        return json(r);
    }

    private HttpResponse<String> poll(String deviceCode) throws Exception {
        return send("POST", "/api/oauth/token", "grant_type=" + URLEncoder.encode(DEVICE_GRANT, StandardCharsets.UTF_8)
                + "&device_code=" + deviceCode + "&client_id=togethertunes-app", null, FORM);
    }

    private String pollError(String deviceCode) throws Exception {
        HttpResponse<String> r = poll(deviceCode);
        assertEquals(400, r.statusCode(), r.body());
        return json(r).get("error").getAsString();
    }

    private static String userCodeBody(String userCode, String decision) {
        JsonObject o = new JsonObject();
        o.addProperty("user_code", userCode);
        if (decision != null) {
            o.addProperty("decision", decision);
        }
        return o.toString();
    }

    @Test
    void deviceCodePendingThenApprovedGivesOneToken() throws Exception {
        JsonObject dc = deviceCode("Living room TV");
        String deviceCode = dc.get("device_code").getAsString();
        String userCode = dc.get("user_code").getAsString();
        assertTrue(userCode.matches("[BCDFGHJKLMNPQRSTVWXZ]{4}-[BCDFGHJKLMNPQRSTVWXZ]{4}"), userCode);
        assertEquals(PUBLIC_BASE_URL + "/link", dc.get("verification_uri").getAsString());
        assertEquals(PUBLIC_BASE_URL + "/link?code=" + userCode, dc.get("verification_uri_complete").getAsString());
        assertEquals(600, dc.get("expires_in").getAsInt());
        assertEquals(5, dc.get("interval").getAsInt());

        assertEquals("authorization_pending", pollError(deviceCode));
        clock.advance(1_000);
        assertEquals("slow_down", pollError(deviceCode));

        // the /link page: entered in lower case without the dash
        String entered = userCode.toLowerCase(java.util.Locale.ROOT).replace("-", "");
        JsonObject found = call(200, "POST", "/api/oauth/device/lookup", userCodeBody(entered, null), admin);
        assertEquals(userCode, found.get("userCode").getAsString());
        assertEquals("Living room TV", found.get("deviceName").getAsString());
        clock.advance(10_000);
        assertEquals("authorization_pending", pollError(deviceCode));
        JsonObject approved = call(200, "POST", "/api/oauth/device/approve", userCodeBody(" " + entered + " ", "allow"),
                admin);
        assertEquals("allow", approved.get("decision").getAsString());
        assertEquals("Living room TV", approved.get("deviceName").getAsString());

        clock.advance(10_000);
        HttpResponse<String> r = poll(deviceCode);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        JsonObject body = json(r);
        assertEquals("Bearer", body.get("token_type").getAsString());
        assertEquals(30L * 24 * 3600, body.get("expires_in").getAsLong());
        String token = body.get("access_token").getAsString();
        assertEquals(json(me(token)), body.getAsJsonObject("user"));
        assertEquals(adminId, body.getAsJsonObject("user").get("id").getAsString());
        clock.advance(10_000);
        assertEquals("invalid_grant", pollError(deviceCode), "one token per device code");

        // listed as an app login with the device name; audited with flow "device"
        boolean listed = false;
        for (JsonElement e : call(200, "GET", "/api/me/sessions", null, admin).getAsJsonArray("items")) {
            JsonObject o = e.getAsJsonObject();
            listed |= o.has("app") && o.get("label").getAsString().equals("Living room TV");
        }
        assertTrue(listed);
        String details = database.read(c -> {
            try (var ps = c.prepareStatement("SELECT details_json FROM audit_log WHERE action = 'app.authorized'");
                 var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                String d = rs.getString(1);
                assertFalse(rs.next());
                return d;
            }
        });
        assertTrue(details.contains("\"flow\":\"device\"") && details.contains("Living room TV"), details);
        assertFalse(details.contains(token) || details.contains(deviceCode) || details.contains(userCode), details);
        // the code is used: the page can't find it any more
        assertEquals("invalid_user_code", errorCode(send("POST", "/api/oauth/device/lookup", userCodeBody(userCode, null),
                admin)));
    }

    @Test
    void deviceCodeDeniedIsAccessDenied() throws Exception {
        JsonObject dc = deviceCode("TV");
        String userCode = dc.get("user_code").getAsString();
        call(200, "POST", "/api/oauth/device/approve", userCodeBody(userCode, "deny"), bob);
        assertEquals("access_denied", pollError(dc.get("device_code").getAsString()));
        HttpResponse<String> again = send("POST", "/api/oauth/device/approve", userCodeBody(userCode, "allow"), bob);
        assertEquals(404, again.statusCode());
        assertEquals("invalid_user_code", errorCode(again));
        assertEquals("invalid_decision", errorCode(send("POST", "/api/oauth/device/approve",
                userCodeBody(deviceCode("TV").get("user_code").getAsString(), "maybe"), bob)));
    }

    @Test
    void deviceCodeExpiresAtExactly600Seconds() throws Exception {
        JsonObject dc = deviceCode("TV");
        String deviceCode = dc.get("device_code").getAsString();
        String userCode = dc.get("user_code").getAsString();
        clock.advance(599_999);
        assertEquals(200, send("POST", "/api/oauth/device/lookup", userCodeBody(userCode, null), admin).statusCode());
        assertEquals("authorization_pending", pollError(deviceCode));
        clock.advance(1);
        assertEquals(404, send("POST", "/api/oauth/device/approve", userCodeBody(userCode, "allow"), admin).statusCode());
        assertEquals("expired_token", pollError(deviceCode));
    }

    @Test
    void deviceCodeRequestErrors() throws Exception {
        HttpResponse<String> client = send("POST", "/api/oauth/device", "client_id=evil", null, FORM);
        assertEquals(401, client.statusCode());
        assertEquals("invalid_client", json(client).get("error").getAsString());
        HttpResponse<String> none = send("POST", "/api/oauth/device", "device_name=TV", null, FORM);
        assertEquals("invalid_request", json(none).get("error").getAsString());
        HttpResponse<String> name = send("POST", "/api/oauth/device", "client_id=togethertunes-app&device_name=a%07b",
                null, FORM);
        assertEquals(400, name.statusCode());
        assertEquals("invalid_request", json(name).get("error").getAsString());
        // JSON works too; no device name → the default
        HttpResponse<String> j = send("POST", "/api/oauth/device", "{\"client_id\":\"togethertunes-app\"}", null, Map.of());
        assertEquals(200, j.statusCode(), j.body());
        assertEquals("TogetherTunes app", call(200, "POST", "/api/oauth/device/lookup",
                userCodeBody(json(j).get("user_code").getAsString(), null), admin).get("deviceName").getAsString());
        assertEquals("invalid_request", json(send("POST", "/api/oauth/token", "grant_type="
                + URLEncoder.encode(DEVICE_GRANT, StandardCharsets.UTF_8) + "&client_id=togethertunes-app", null, FORM))
                .get("error").getAsString());
        assertEquals("invalid_grant", pollError("y".repeat(43)));
    }

    @Test
    void wrongUserCodesAreRateLimited() throws Exception {
        String good = deviceCode("TV").get("user_code").getAsString();
        String wrong = good.equals("BCDF-GHJK") ? "LMNP-QRST" : "BCDF-GHJK";
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = send("POST", "/api/oauth/device/lookup", userCodeBody(i % 2 == 0 ? wrong : "nonsense",
                    null), bob);
            assertEquals(404, r.statusCode(), r.body());
            assertEquals("invalid_user_code", errorCode(r));
            clock.advance(1_000);
        }
        HttpResponse<String> limited = send("POST", "/api/oauth/device/lookup", userCodeBody(good, null), bob);
        assertEquals(429, limited.statusCode());
        assertEquals("rate_limited", errorCode(limited));
        long retryAfter = Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(retryAfter > 580 && retryAfter <= 600, "" + retryAfter);
        // approve too, and the IP is limited for everyone (all of this comes from 127.0.0.1)
        assertEquals(429, send("POST", "/api/oauth/device/approve", userCodeBody(good, "allow"), bob).statusCode());
        assertEquals(429, send("POST", "/api/oauth/device/lookup", userCodeBody(good, null), admin).statusCode());
        // ten minutes after the first wrong try, one more try
        clock.advance(600_000 - 10_000);
        String fresh = deviceCode("TV").get("user_code").getAsString(); // the first one just expired
        assertEquals(200, send("POST", "/api/oauth/device/lookup", userCodeBody(fresh, null), bob).statusCode());
    }

    @Test
    void aDisabledUsersDeviceCodeGivesNoToken() throws Exception {
        JsonObject dc = deviceCode("TV");
        call(200, "POST", "/api/oauth/device/approve", userCodeBody(dc.get("user_code").getAsString(), "allow"), bob);
        String bobId = call(200, "GET", "/api/me", null, bob).get("id").getAsString();
        call(200, "PATCH", "/api/admin/users/" + bobId, "{\"disabled\":true}", admin);
        assertEquals("invalid_grant", pollError(dc.get("device_code").getAsString()));
    }

    @Test
    void onlyAUsersCookieSessionWithTheRightOriginApprovesADevice() throws Exception {
        String userCode = deviceCode("TV").get("user_code").getAsString();
        for (String path : new String[] {"/api/oauth/device/lookup", "/api/oauth/device/approve"}) {
            String body = userCodeBody(userCode, "allow");
            assertEquals(401, send("POST", path, body, null).statusCode(), path);
            String guest = cookie(send("POST", "/api/me/guest", null, null), "gid");
            assertEquals(401, send("POST", path, body, guest).statusCode(), path);
            String token = json(tokenForm(allow(admin), VERIFIER)).get("access_token").getAsString();
            HttpResponse<String> bearer = send("POST", path, body, null, Map.of("Authorization", "Bearer " + token));
            assertEquals(403, bearer.statusCode(), path);
            assertEquals("cookie_session_required", errorCode(bearer));
            HttpResponse<String> noOrigin = send("POST", path, body, admin, Map.of());
            assertEquals(403, noOrigin.statusCode(), path);
            assertEquals("origin_not_allowed", errorCode(noOrigin));
            HttpResponse<String> evil = send("POST", path, body, admin, Map.of("Origin", "https://evil.example"));
            assertEquals(403, evil.statusCode(), path);
            assertEquals("origin_not_allowed", errorCode(evil));
        }
        // none of that counted as a wrong code, and the code is still pending
        assertEquals(200, send("POST", "/api/oauth/device/lookup", userCodeBody(userCode, null), admin).statusCode());
    }
}
