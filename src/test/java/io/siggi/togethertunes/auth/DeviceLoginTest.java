package io.siggi.togethertunes.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The app login's device code fallback ({@link DeviceLogin}, {@code docs/auth.md#app-login}, RFC 8628). */
class DeviceLoginTest {
    private static final String CLIENT = AppLogin.CLIENT_ID;

    @TempDir
    Path dir;

    private Database db;
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private DeviceLogin device;
    private Accounts accounts;
    private String userId;

    @BeforeEach
    void setUp() throws Exception {
        db = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        device = new AppLogin(db, clock).device();
        accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        userId = accounts.createLocal("alice", null, "alice-password", false, null, "account.register").id();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private String error(String deviceCode) {
        return assertThrows(AppLogin.OAuthError.class, () -> device.poll(deviceCode, CLIENT, "TTApp", "192.0.2.1"))
                .error();
    }

    private long count(String sql) throws Exception {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    @Test
    void userCodesAreEightUnambiguousCharactersShownWithADash() throws Exception {
        Pattern shown = Pattern.compile("^[BCDFGHJKLMNPQRSTVWXZ]{4}-[BCDFGHJKLMNPQRSTVWXZ]{4}$");
        Set<Character> seen = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String code = DeviceLogin.newUserCode();
            assertEquals(8, code.length());
            assertTrue(shown.matcher(DeviceLogin.formatUserCode(code)).matches(), code);
            code.chars().forEach(ch -> seen.add((char) ch));
        }
        assertEquals(20, seen.size(), "every character of the alphabet comes up");
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        assertTrue(shown.matcher(issued.userCode()).matches(), issued.userCode());
        assertEquals(600, issued.expiresInSeconds());
        assertEquals(5, issued.intervalSeconds());
        assertTrue(Tokens.isWellFormed(issued.deviceCode()));
        // stored hashed, user code without the dash
        assertEquals(0, count("SELECT COUNT(*) FROM oauth_device_codes WHERE device_code_hash = '" + issued.deviceCode() + "'"));
        assertEquals(1, count("SELECT COUNT(*) FROM oauth_device_codes WHERE device_code_hash = '"
                + Tokens.hash(issued.deviceCode()) + "' AND user_code = '" + issued.userCode().replace("-", "") + "'"));
        assertFalse(issued.toString().contains(issued.deviceCode()));
    }

    @Test
    void entryIsCaseAndDashInsensitive() {
        assertEquals("BCDFGHJK", DeviceLogin.normalizeUserCode("BCDF-GHJK"));
        assertEquals("BCDFGHJK", DeviceLogin.normalizeUserCode("bcdf-ghjk"));
        assertEquals("BCDFGHJK", DeviceLogin.normalizeUserCode("bcdfghjk"));
        assertEquals("BCDFGHJK", DeviceLogin.normalizeUserCode(" BC-DF GH-JK "));
        assertNull(DeviceLogin.normalizeUserCode("BCDF-GHJ"));
        assertNull(DeviceLogin.normalizeUserCode("BCDF-GHJKL"));
        assertNull(DeviceLogin.normalizeUserCode("ABCD-EFGH"), "vowels aren't in the alphabet");
        assertNull(DeviceLogin.normalizeUserCode("BCDF-GHJ1"));
        assertNull(DeviceLogin.normalizeUserCode("BCDF-GHJK"), "Kelvin sign isn't K");
        assertNull(DeviceLogin.normalizeUserCode(""));
        assertNull(DeviceLogin.normalizeUserCode(null));
        assertNull(DeviceLogin.normalizeUserCode("B".repeat(100)));
    }

    @Test
    void pendingThenAllowedGivesOneToken() throws Exception {
        DeviceLogin.Issued issued = device.issue(CLIENT, "Living room TV");
        assertEquals("authorization_pending", error(issued.deviceCode()));
        clock.advance(5_000);
        DeviceLogin.Pending pending = device.lookup(issued.userCode().toLowerCase().replace("-", ""));
        assertNotNull(pending);
        assertEquals(issued.userCode(), pending.userCode());
        assertEquals("Living room TV", pending.deviceName());
        assertNotNull(device.decide(issued.userCode(), userId, true));
        assertNull(device.lookup(issued.userCode()), "decided: no longer pending");
        assertNull(device.decide(issued.userCode(), userId, false), "decided once");
        AppLogin.Exchanged done = device.poll(issued.deviceCode(), CLIENT, "TTApp", "192.0.2.1");
        assertEquals(userId, done.userId());
        assertEquals("Living room TV", done.deviceName());
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE label = 'Living room TV' AND app_client_id = '"
                + CLIENT + "' AND kind = 'bearer'"));
        clock.advance(5_000);
        assertEquals("invalid_grant", error(issued.deviceCode()), "at most one token");
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE label = 'Living room TV'"));
    }

    @Test
    void deniedIsAccessDenied() throws Exception {
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        assertNotNull(device.decide(issued.userCode(), userId, false));
        assertEquals("access_denied", error(issued.deviceCode()));
        clock.advance(5_000);
        assertEquals("access_denied", error(issued.deviceCode()));
        assertEquals(0, count("SELECT COUNT(*) FROM sessions"));
    }

    @Test
    void expiresAtExactly600Seconds() throws Exception {
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        clock.advance(599_999);
        assertNotNull(device.lookup(issued.userCode()));
        assertEquals("authorization_pending", error(issued.deviceCode()));
        clock.advance(1);
        assertNull(device.lookup(issued.userCode()));
        assertNull(device.decide(issued.userCode(), userId, true));
        assertEquals("expired_token", error(issued.deviceCode()));

        // allowed in time but fetched too late: expired too
        DeviceLogin.Issued late = device.issue(CLIENT, "TV");
        assertNotNull(device.decide(late.userCode(), userId, true));
        clock.advance(600_000);
        assertEquals("expired_token", error(late.deviceCode()));
    }

    @Test
    void pollingFasterThanTheIntervalSlowsDown() throws Exception {
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        assertEquals("authorization_pending", error(issued.deviceCode()));
        clock.advance(4_999);
        assertEquals("slow_down", error(issued.deviceCode()), "interval now 10 s");
        clock.advance(9_999);
        assertEquals("slow_down", error(issued.deviceCode()), "interval now 15 s");
        clock.advance(15_000);
        assertEquals("authorization_pending", error(issued.deviceCode()));
        clock.advance(15_000);
        assertEquals("authorization_pending", error(issued.deviceCode()));
        assertEquals(15, count("SELECT interval_s FROM oauth_device_codes"));
        // allowed meanwhile: a fast poll still slows down first, then gets the token
        device.decide(issued.userCode(), userId, true);
        clock.advance(1_000);
        assertEquals("slow_down", error(issued.deviceCode()));
        clock.advance(20_000);
        assertEquals(userId, device.poll(issued.deviceCode(), CLIENT, "TTApp", "192.0.2.1").userId());
    }

    @Test
    void aDisabledOrDeletedUserGetsNoToken() throws Exception {
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        device.decide(issued.userCode(), userId, true);
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE users SET disabled = 1 WHERE id = ?")) {
                ps.setString(1, userId);
                ps.executeUpdate();
            }
            return null;
        });
        assertEquals("invalid_grant", error(issued.deviceCode()));
        assertEquals(0, count("SELECT COUNT(*) FROM sessions"));
    }

    @Test
    void badRequests() throws Exception {
        assertEquals("invalid_client", assertThrows(AppLogin.OAuthError.class, () -> device.issue("evil", "TV")).error());
        assertEquals(401, assertThrows(AppLogin.OAuthError.class, () -> device.issue("evil", "TV")).status());
        assertEquals("invalid_request", assertThrows(AppLogin.OAuthError.class, () -> device.issue(null, "TV")).error());
        DeviceLogin.Issued issued = device.issue(CLIENT, "TV");
        assertEquals("invalid_client", assertThrows(AppLogin.OAuthError.class,
                () -> device.poll(issued.deviceCode(), "evil", null, null)).error());
        assertEquals("invalid_request", assertThrows(AppLogin.OAuthError.class,
                () -> device.poll(null, CLIENT, null, null)).error());
        assertEquals("invalid_grant", error("x".repeat(43)));
        assertEquals("invalid_grant", error(Tokens.newToken()));
    }

    @Test
    void wrongCodesAreLimitedPerUserAndPerIp() {
        for (int i = 0; i < DeviceLogin.MAX_WRONG; i++) {
            device.checkTries("u1", "192.0.2.1");
            device.wrongTry("u1", "192.0.2.1");
            clock.advance(1_000);
        }
        // the user, from anywhere
        HttpError byUser = assertThrows(HttpError.class, () -> device.checkTries("u1", "198.51.100.7"));
        assertEquals(429, byUser.status());
        assertEquals("rate_limited", byUser.code());
        // the IP, for anyone
        assertThrows(HttpError.class, () -> device.checkTries("u2", "192.0.2.1"));
        // IPv6 by /64
        for (int i = 0; i < DeviceLogin.MAX_WRONG; i++) {
            device.wrongTry("u3", "2001:db8::" + i);
        }
        assertThrows(HttpError.class, () -> device.checkTries("u4", "2001:db8::ffff"));
        device.checkTries("u4", "2001:db8:1::1");
        device.checkTries("u2", "198.51.100.7");
        // the oldest wrong try leaves the 10-minute window: one more try
        clock.advance(DeviceLogin.WRONG_WINDOW_MS - 10_000);
        device.checkTries("u1", "192.0.2.1");
        device.wrongTry("u1", "192.0.2.1");
        assertThrows(HttpError.class, () -> device.checkTries("u1", "192.0.2.1"));
        clock.advance(DeviceLogin.WRONG_WINDOW_MS);
        device.checkTries("u1", "192.0.2.1");
    }

    @Test
    void sweptTenMinutesAfterExpiry() throws Exception {
        device.issue(CLIENT, "TV");
        clock.advance(DeviceLogin.TTL_MS + DeviceLogin.SWEEP_GRACE_MS - 1);
        assertEquals(0, device.sweep());
        clock.advance(1);
        assertEquals(1, device.sweep());
    }
}
