package io.siggi.togethertunes.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.http.HttpError;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The app login's codes and PKCE ({@link AppLogin}, {@code docs/auth.md#app-login}). */
class AppLoginTest {
    /** RFC 7636 appendix B. */
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private static final String REDIRECT = "http://127.0.0.1:49152/callback";

    @TempDir
    Path dir;

    private Database db;
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private AppLogin login;
    private Sessions sessions;
    private String userId;

    @BeforeEach
    void setUp() throws Exception {
        db = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        login = new AppLogin(db, clock);
        sessions = new Sessions(db, clock);
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        userId = accounts.createLocal("alice", null, "alice-password", false, null, "account.register").id();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static Map<String, String> params() {
        Map<String, String> p = new HashMap<>();
        p.put("response_type", "code");
        p.put("client_id", "togethertunes-app");
        p.put("redirect_uri", REDIRECT);
        p.put("code_challenge", CHALLENGE);
        p.put("code_challenge_method", "S256");
        p.put("state", "xyz");
        p.put("device_name", "Siggi's  Mac");
        return p;
    }

    private static Map<String, String> with(String name, String value) {
        Map<String, String> p = params();
        if (value == null) {
            p.remove(name);
        } else {
            p.put(name, value);
        }
        return p;
    }

    private static String problem(Map<String, String> p) {
        return assertThrows(HttpError.class, () -> AppLogin.validate(p)).code();
    }

    // ------------------------------------------------------------------ PKCE and validation

    @Test
    void pkceMatchesTheRfcTestVector() {
        assertEquals(CHALLENGE, AppLogin.s256(VERIFIER));
        assertTrue(AppLogin.verifierMatches(VERIFIER, CHALLENGE));
        assertFalse(AppLogin.verifierMatches(VERIFIER.substring(1) + "A", CHALLENGE));
        assertFalse(AppLogin.verifierMatches("short", AppLogin.s256("short")), "verifiers are 43 to 128 characters");
        assertFalse(AppLogin.verifierMatches(null, CHALLENGE));
    }

    @Test
    void aValidRequestIsCleaned() {
        AppLogin.AuthorizeRequest r = AppLogin.validate(params());
        assertEquals("togethertunes-app", r.clientId());
        assertEquals(REDIRECT, r.redirectUri());
        assertEquals("xyz", r.state());
        assertEquals("Siggi's Mac", r.deviceName());
        assertEquals("TogetherTunes app", AppLogin.validate(with("device_name", null)).deviceName());
        assertEquals("TogetherTunes app", AppLogin.validate(with("device_name", "   ")).deviceName());
        assertNull(AppLogin.validate(with("state", null)).state());
        assertEquals("x".repeat(512), AppLogin.validate(with("state", "x".repeat(512))).state());
        assertEquals("d".repeat(64), AppLogin.validate(with("device_name", "d".repeat(64))).deviceName());
        assertEquals(CHALLENGE + "a".repeat(85), AppLogin.validate(with("code_challenge", CHALLENGE + "a".repeat(85)))
                .codeChallenge());
    }

    @Test
    void everyBadParameterIsRefused() {
        assertEquals("unsupported_response_type", problem(with("response_type", "token")));
        assertEquals("unsupported_response_type", problem(with("response_type", null)));
        assertEquals("invalid_client", problem(with("client_id", "other-app")));
        assertEquals("invalid_client", problem(with("client_id", null)));
        assertEquals("unsupported_challenge_method", problem(with("code_challenge_method", "plain")));
        assertEquals("unsupported_challenge_method", problem(with("code_challenge_method", null)));
        assertEquals("invalid_code_challenge", problem(with("code_challenge", null)));
        assertEquals("invalid_code_challenge", problem(with("code_challenge", "a".repeat(42))));
        assertEquals("invalid_code_challenge", problem(with("code_challenge", "a".repeat(129))));
        assertEquals("invalid_code_challenge", problem(with("code_challenge", CHALLENGE.substring(1) + "=")));
        assertEquals("invalid_state", problem(with("state", "x".repeat(513))));
        assertEquals("invalid_state", problem(with("state", "a\nb")));
        assertEquals("invalid_state", problem(with("state", "")));
        assertEquals("invalid_device_name", problem(with("device_name", "d".repeat(65))));
        assertEquals("invalid_device_name", problem(with("device_name", "a\u0000b")));
        assertEquals("invalid_device_name", problem(with("device_name", "a‮b")));
    }

    @Test
    void onlyTheListedRedirectsAreAllowed() {
        for (String ok : List.of("http://127.0.0.1:1/callback", "http://127.0.0.1:65535/callback",
                "http://[::1]:8080/callback", "togethertunes://auth/callback")) {
            assertTrue(AppLogin.validRedirectUri(ok), ok);
            assertEquals(ok, AppLogin.validate(with("redirect_uri", ok)).redirectUri());
        }
        for (String bad : List.of("http://localhost:8080/callback", "http://127.0.0.1/callback",
                "http://127.0.0.1:0/callback", "http://127.0.0.1:65536/callback", "http://127.0.0.1:08080/callback",
                "https://127.0.0.1:8080/callback", "http://127.0.0.2:8080/callback", "http://[::2]:8080/callback",
                "http://127.0.0.1:8080/other", "http://127.0.0.1:8080/callback/", "http://127.0.0.1:8080/callback?x=1",
                "http://127.0.0.1:8080/callback#f", "http://user@127.0.0.1:8080/callback", "HTTP://127.0.0.1:8080/callback",
                "http://evil.example/callback", "https://evil.example/callback", "togethertunes://auth/other",
                "togethertunes://auth/callback?x=1", "togethertunes://evil/callback", "other://auth/callback",
                "javascript:alert(1)", "")) {
            assertFalse(AppLogin.validRedirectUri(bad), bad);
            assertEquals("invalid_redirect_uri", problem(with("redirect_uri", bad)), bad);
        }
        assertEquals("invalid_redirect_uri", problem(with("redirect_uri", null)));
    }

    // ------------------------------------------------------------------ codes

    private String issue() throws Exception {
        return login.issue(userId, AppLogin.validate(params()));
    }

    private AppLogin.OAuthError fails(String code, String redirect, String client, String verifier) {
        return assertThrows(AppLogin.OAuthError.class,
                () -> login.exchange(code, redirect, client, verifier, "TTApp/1", null));
    }

    @Test
    void aCodeGivesALabelledBearerSessionOnce() throws Exception {
        String code = issue();
        AppLogin.Exchanged done = login.exchange(code, REDIRECT, "togethertunes-app", VERIFIER, "TTApp/1", "10.0.0.1");
        assertEquals(userId, done.userId());
        assertEquals("Siggi's Mac", done.deviceName());
        Sessions.SessionView view = sessions.list(userId, null, 50).items().get(0);
        assertEquals(done.session().sessionId(), view.id());
        assertEquals("bearer", view.kind());
        assertTrue(view.app());
        assertEquals("Siggi's Mac", view.label());
        assertEquals(done.session().expiresAt(), clock.millis() + Sessions.LIFETIME_MS);
        assertTrue(Tokens.isWellFormed(done.session().token()));
        // only the hash is stored
        assertEquals(1, count("SELECT COUNT(*) FROM oauth_codes WHERE code_hash = '" + Tokens.hash(code) + "'"));
        assertEquals(0, count("SELECT COUNT(*) FROM oauth_codes WHERE code_hash = '" + code + "'"));
    }

    @Test
    void reuseFailsAndRevokesTheFirstToken() throws Exception {
        String code = issue();
        AppLogin.Exchanged first = login.exchange(code, REDIRECT, "togethertunes-app", VERIFIER, null, null);
        assertEquals("invalid_grant", fails(code, REDIRECT, "togethertunes-app", VERIFIER).error());
        assertEquals(0, sessions.list(userId, null, 50).items().stream()
                .filter(s -> s.id().equals(first.session().sessionId())).count(), "the first token is revoked");
    }

    @Test
    void aCodeExpiresAtExactlySixtySeconds() throws Exception {
        String early = issue();
        String late = issue();
        clock.advance(AppLogin.CODE_TTL_MS - 1);
        login.exchange(early, REDIRECT, "togethertunes-app", VERIFIER, null, null);
        clock.advance(1);
        assertEquals("invalid_grant", fails(late, REDIRECT, "togethertunes-app", VERIFIER).error());
    }

    @Test
    void wrongVerifierRedirectOrClientFails() throws Exception {
        String code = issue();
        assertEquals("invalid_grant", fails(code, REDIRECT, "togethertunes-app", "x".repeat(43)).error());
        assertEquals("invalid_grant", fails(code, "http://127.0.0.1:49153/callback", "togethertunes-app", VERIFIER).error());
        AppLogin.OAuthError client = fails(code, REDIRECT, "other-app", VERIFIER);
        assertEquals("invalid_client", client.error());
        assertEquals(401, client.status());
        AppLogin.OAuthError missing = fails(code, REDIRECT, "togethertunes-app", null);
        assertEquals("invalid_request", missing.error());
        assertEquals(400, missing.status());
        assertEquals("invalid_grant", fails("unknown", REDIRECT, "togethertunes-app", VERIFIER).error());
        assertEquals("invalid_grant", fails(Tokens.newToken(), REDIRECT, "togethertunes-app", VERIFIER).error());
        // failed attempts don't use the code up
        login.exchange(code, REDIRECT, "togethertunes-app", VERIFIER, null, null);
    }

    @Test
    void aDisabledOrDeletedUsersCodeFails() throws Exception {
        String code = issue();
        String other = issue();
        exec("UPDATE users SET disabled = 1 WHERE id = '" + userId + "'");
        assertEquals("invalid_grant", fails(code, REDIRECT, "togethertunes-app", VERIFIER).error());
        exec("UPDATE users SET disabled = 0, deleted_at = 1 WHERE id = '" + userId + "'");
        assertEquals("invalid_grant", fails(other, REDIRECT, "togethertunes-app", VERIFIER).error());
    }

    @Test
    void expiredCodesAreSwept() throws Exception {
        issue();
        clock.advance(AppLogin.CODE_TTL_MS + AppLogin.SWEEP_GRACE_MS - 1);
        assertEquals(0, login.sweep());
        clock.advance(1);
        assertEquals(1, login.sweep());
        assertEquals(0, count("SELECT COUNT(*) FROM oauth_codes"));
    }

    private void exec(String sql) throws Exception {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.executeUpdate();
            }
            return null;
        });
    }

    private int count(String sql) throws Exception {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        });
    }
}
