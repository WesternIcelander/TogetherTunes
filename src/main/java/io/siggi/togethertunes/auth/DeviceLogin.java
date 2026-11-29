package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.IpKeys;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The app login's device code fallback ({@code docs/auth.md#app-login}, RFC 8628): an app asks for a
 * device code ({@link #issue}), shows the user code and {@code /link}, and polls the token endpoint
 * ({@link #poll}); the user enters the user code at {@code /link} while signed in ({@link #lookup}) and
 * allows or denies ({@link #decide}).
 *
 * <p>The device code is 256 random bits stored as its SHA-256
 * ({@code oauth_device_codes.device_code_hash}). The user code is {@value #USER_CODE_LENGTH} characters
 * from {@value #ALPHABET} (20<sup>8</sup> codes), shown as {@code XXXX-XXXX} and entered case- and
 * dash-insensitively ({@link #normalizeUserCode}). Both are valid {@link #TTL_MS} (expired from exactly
 * 600 s on). Wrong user codes are limited to {@value #MAX_WRONG} per user and per IP per
 * {@link #WRONG_WINDOW_MS} ({@link #checkTries}, {@link #wrongTry}); that and the short life are the
 * protection against guessing. A device code gives at most one token.
 */
public final class DeviceLogin {
    /** The grant type of the token endpoint's polls. */
    public static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code";
    /** The user code's characters: consonants without vowels (no words) and no look-alikes. */
    public static final String ALPHABET = "BCDFGHJKLMNPQRSTVWXZ";
    /** Characters in a user code. */
    public static final int USER_CODE_LENGTH = 8;
    /** How long a device code is valid. */
    public static final long TTL_MS = 600_000;
    /** The polling interval an app starts with, in seconds. */
    public static final int INTERVAL_S = 5;
    /** How much {@code slow_down} adds to the interval, in seconds (RFC 8628 §3.5). */
    public static final int SLOW_DOWN_S = 5;
    /** Wrong user codes allowed per user and per IP within {@link #WRONG_WINDOW_MS}. */
    public static final int MAX_WRONG = 10;
    /** The window of {@link #MAX_WRONG}. */
    public static final long WRONG_WINDOW_MS = 600_000;
    /** Device codes are kept this long after they expire, then swept. */
    public static final long SWEEP_GRACE_MS = 10 * 60_000;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_KEYS = 100_000;

    private final Database db;
    private final Clock clock;
    /** Wrong user code entries per key ({@code u:<user id>}, {@code ip:<ip key>}), oldest first. */
    private final Map<String, ArrayDeque<Long>> wrong = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ArrayDeque<Long>> eldest) {
            return size() > MAX_KEYS;
        }
    };

    /** A new device code for an app; {@code userCode} formatted ({@code XXXX-XXXX}). */
    public record Issued(String deviceCode, String userCode, long expiresInSeconds, int intervalSeconds) {
        @Override
        public String toString() {
            return "Issued[userCode=" + userCode + "]";
        }
    }

    /** A pending device code as the {@code /link} page shows it. */
    public record Pending(String userCode, String deviceName) {
    }

    public DeviceLogin(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
    }

    // ------------------------------------------------------------------ user codes

    /** A random user code, normalized (no dash). */
    static String newUserCode() {
        StringBuilder sb = new StringBuilder(USER_CODE_LENGTH);
        for (int i = 0; i < USER_CODE_LENGTH; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** {@code BCDFGHJK} → {@code BCDF-GHJK}. */
    public static String formatUserCode(String normalized) {
        return normalized.substring(0, 4) + "-" + normalized.substring(4);
    }

    /**
     * A user code as entered, normalized: dashes and whitespace removed, upper case. {@code null} when
     * it isn't {@value #USER_CODE_LENGTH} characters from {@value #ALPHABET} then.
     */
    public static String normalizeUserCode(String entered) {
        if (entered == null || entered.length() > 64) {
            return null;
        }
        StringBuilder sb = new StringBuilder(USER_CODE_LENGTH);
        for (int i = 0; i < entered.length(); i++) {
            char c = entered.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            char u = Character.toUpperCase(c);
            if (c > 0x7f || ALPHABET.indexOf(u) < 0) {
                return null;
            }
            sb.append(u);
        }
        return sb.length() == USER_CODE_LENGTH ? sb.toString() : null;
    }

    // ------------------------------------------------------------------ issue

    /**
     * Issues a device code for the app (RFC 8628 §3.2).
     *
     * @param deviceName cleaned already ({@link AppLogin#cleanDeviceName})
     * @throws AppLogin.OAuthError {@code 401 invalid_client} (not the apps' client id)
     */
    public Issued issue(String clientId, String deviceName) throws SQLException, AppLogin.OAuthError {
        if (clientId == null || clientId.isEmpty()) {
            throw new AppLogin.OAuthError(400, "invalid_request", "client_id is required");
        }
        if (!AppLogin.CLIENT_ID.equals(clientId)) {
            throw new AppLogin.OAuthError(401, "invalid_client", "Unknown client_id");
        }
        String deviceCode = Tokens.newToken();
        long now = EpochMs.now(clock);
        String userCode = db.write(c -> {
            sweep(c, now);
            String code = null;
            for (int i = 0; i < 20 && code == null; i++) {
                String candidate = newUserCode();
                try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM oauth_device_codes WHERE user_code = ?")) {
                    ps.setString(1, candidate);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            code = candidate;
                        }
                    }
                }
            }
            if (code == null) {
                throw new SQLException("No free user code");
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO oauth_device_codes (id, device_code_hash, user_code, client_id, device_name, created_at,"
                            + " expires_at, interval_s) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, UuidV7.newId());
                ps.setString(2, Tokens.hash(deviceCode));
                ps.setString(3, code);
                ps.setString(4, clientId);
                ps.setString(5, deviceName);
                ps.setLong(6, now);
                ps.setLong(7, now + TTL_MS);
                ps.setInt(8, INTERVAL_S);
                ps.executeUpdate();
            }
            return code;
        });
        return new Issued(deviceCode, formatUserCode(userCode), TTL_MS / 1000, INTERVAL_S);
    }

    // ------------------------------------------------------------------ the /link page

    /**
     * Refuses with {@code 429 rate_limited} (and {@code Retry-After}) while the user or the IP has
     * {@value #MAX_WRONG} wrong user codes within the last {@link #WRONG_WINDOW_MS}.
     */
    public void checkTries(String userId, String ip) {
        long now = clock.millis();
        long wait = 0;
        synchronized (wrong) {
            for (String key : keys(userId, ip)) {
                ArrayDeque<Long> times = wrong.get(key);
                if (times == null) {
                    continue;
                }
                prune(times, now);
                if (times.size() >= MAX_WRONG) {
                    wait = Math.max(wait, times.peekFirst() + WRONG_WINDOW_MS - now);
                }
            }
        }
        if (wait > 0) {
            throw HttpError.tooManyRequests("Too many wrong codes; try again later", wait);
        }
    }

    /** Counts a wrong user code against the user and the IP. */
    public void wrongTry(String userId, String ip) {
        long now = clock.millis();
        synchronized (wrong) {
            for (String key : keys(userId, ip)) {
                ArrayDeque<Long> times = wrong.computeIfAbsent(key, k -> new ArrayDeque<>());
                prune(times, now);
                times.addLast(now);
            }
        }
    }

    private static void prune(ArrayDeque<Long> times, long now) {
        while (!times.isEmpty() && times.peekFirst() <= now - WRONG_WINDOW_MS) {
            times.removeFirst();
        }
    }

    private static String[] keys(String userId, String ip) {
        String addr = ip == null ? "" : ip;
        String ipKey = IpKeys.ipKey(addr);
        return new String[]{"u:" + userId, "ip:" + (ipKey == null ? addr : ipKey)};
    }

    /**
     * The pending device code with this user code (as entered), or {@code null} when there is none:
     * unknown, malformed, expired, or decided already. Doesn't count tries; the caller does.
     */
    public Pending lookup(String entered) throws SQLException {
        String code = normalizeUserCode(entered);
        if (code == null) {
            return null;
        }
        long now = EpochMs.now(clock);
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT device_name FROM oauth_device_codes WHERE user_code = ? AND decision IS NULL AND expires_at > ?")) {
                ps.setString(1, code);
                ps.setLong(2, now);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new Pending(formatUserCode(code), rs.getString(1)) : null;
                }
            }
        });
    }

    /**
     * Records the user's Allow or Deny for a pending device code; returns it, or {@code null} when there
     * is no pending code with this user code (as in {@link #lookup}).
     */
    public Pending decide(String entered, String userId, boolean allow) throws SQLException {
        String code = normalizeUserCode(entered);
        if (code == null) {
            return null;
        }
        long now = EpochMs.now(clock);
        return db.write(c -> {
            String deviceName;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT device_name FROM oauth_device_codes WHERE user_code = ? AND decision IS NULL AND expires_at > ?")) {
                ps.setString(1, code);
                ps.setLong(2, now);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    deviceName = rs.getString(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE oauth_device_codes SET user_id = ?, decision = ?, decided_at = ?"
                            + " WHERE user_code = ? AND decision IS NULL AND expires_at > ?")) {
                ps.setString(1, userId);
                ps.setString(2, allow ? "allow" : "deny");
                ps.setLong(3, now);
                ps.setString(4, code);
                ps.setLong(5, now);
                if (ps.executeUpdate() == 0) {
                    return null;
                }
            }
            return new Pending(formatUserCode(code), deviceName);
        });
    }

    // ------------------------------------------------------------------ polling

    private sealed interface Outcome {
    }

    private record Ok(AppLogin.Exchanged exchanged) implements Outcome {
    }

    private record Failed(AppLogin.OAuthError error) implements Outcome {
    }

    /**
     * The app's poll (RFC 8628 §3.4, §3.5): the token once the user allowed, else
     * {@code authorization_pending}, {@code slow_down} (polled sooner than the interval after the
     * previous poll; the interval grows by {@value #SLOW_DOWN_S} s), {@code access_denied},
     * {@code expired_token}; {@code invalid_grant} for an unknown or used device code or a disabled user.
     *
     * @throws AppLogin.OAuthError {@code 400} with the error above, {@code 400 invalid_request} (a
     *                             parameter missing), {@code 401 invalid_client}
     */
    public AppLogin.Exchanged poll(String deviceCode, String clientId, String userAgent, String ip)
            throws SQLException, AppLogin.OAuthError {
        if (deviceCode == null || deviceCode.isEmpty() || clientId == null || clientId.isEmpty()) {
            throw new AppLogin.OAuthError(400, "invalid_request", "device_code and client_id are required");
        }
        if (!AppLogin.CLIENT_ID.equals(clientId)) {
            throw new AppLogin.OAuthError(401, "invalid_client", "Unknown client_id");
        }
        if (!Tokens.isWellFormed(deviceCode)) {
            throw grant("Unknown device code");
        }
        String hash = Tokens.hash(deviceCode);
        long now = EpochMs.now(clock);
        Outcome outcome = db.write(c -> {
            String id;
            String boundClient;
            String deviceName;
            long expiresAt;
            int interval;
            Long lastPoll;
            String userId;
            String decision;
            boolean used;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, client_id, device_name, expires_at, interval_s, last_poll_at, user_id, decision, used_at"
                            + " FROM oauth_device_codes WHERE device_code_hash = ?")) {
                ps.setString(1, hash);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new Failed(grant("Unknown device code"));
                    }
                    id = rs.getString(1);
                    boundClient = rs.getString(2);
                    deviceName = rs.getString(3);
                    expiresAt = rs.getLong(4);
                    interval = rs.getInt(5);
                    long lp = rs.getLong(6);
                    lastPoll = rs.wasNull() ? null : lp;
                    userId = rs.getString(7);
                    decision = rs.getString(8);
                    rs.getLong(9);
                    used = !rs.wasNull();
                }
            }
            if (used) {
                return new Failed(grant("This device code was used already"));
            }
            if (!boundClient.equals(clientId)) {
                return new Failed(grant("This device code was issued to another client"));
            }
            if (now >= expiresAt) {
                return new Failed(new AppLogin.OAuthError(400, "expired_token", "The device code expired"));
            }
            if (lastPoll != null && now - lastPoll < interval * 1000L) {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE oauth_device_codes SET interval_s = ?, last_poll_at = ? WHERE id = ?")) {
                    ps.setInt(1, interval + SLOW_DOWN_S);
                    ps.setLong(2, now);
                    ps.setString(3, id);
                    ps.executeUpdate();
                }
                return new Failed(new AppLogin.OAuthError(400, "slow_down",
                        "Polled too often; wait " + (interval + SLOW_DOWN_S) + " s between polls"));
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE oauth_device_codes SET last_poll_at = ? WHERE id = ?")) {
                ps.setLong(1, now);
                ps.setString(2, id);
                ps.executeUpdate();
            }
            if (decision == null) {
                return new Failed(new AppLogin.OAuthError(400, "authorization_pending",
                        "The user hasn't entered the code yet"));
            }
            if (!decision.equals("allow") || userId == null) {
                return new Failed(new AppLogin.OAuthError(400, "access_denied", "The user denied the request"));
            }
            if (!AppLogin.userEnabled(c, userId)) {
                return new Failed(grant("The account is disabled"));
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE oauth_device_codes SET used_at = ? WHERE id = ? AND used_at IS NULL")) {
                ps.setLong(1, now);
                ps.setString(2, id);
                if (ps.executeUpdate() == 0) {
                    return new Failed(grant("This device code was used already"));
                }
            }
            Sessions.Created session = new Sessions(db, clock).create(c, userId, Actor.Via.BEARER, userAgent, ip,
                    deviceName, boundClient);
            try (PreparedStatement ps = c.prepareStatement("UPDATE oauth_device_codes SET session_id = ? WHERE id = ?")) {
                ps.setString(1, session.sessionId());
                ps.setString(2, id);
                ps.executeUpdate();
            }
            return new Ok(new AppLogin.Exchanged(userId, session, deviceName));
        });
        return switch (outcome) {
            case Ok ok -> ok.exchanged();
            case Failed failed -> throw failed.error();
        };
    }

    private static AppLogin.OAuthError grant(String description) {
        return new AppLogin.OAuthError(400, "invalid_grant", description);
    }

    /** Deletes the device codes that expired more than {@link #SWEEP_GRACE_MS} ago; how many. */
    public int sweep() throws SQLException {
        long now = EpochMs.now(clock);
        return db.write(c -> sweep(c, now));
    }

    private static int sweep(Connection c, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM oauth_device_codes WHERE expires_at <= ?")) {
            ps.setLong(1, now - SWEEP_GRACE_MS);
            return ps.executeUpdate();
        }
    }
}
