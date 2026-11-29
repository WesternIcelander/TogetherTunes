package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App login with the authorization code and PKCE ({@code docs/auth.md#app-login}, RFC 6749, RFC 7636,
 * RFC 8252): the desktop and mobile apps send the user to {@code /authorize} in the system browser;
 * after the consent page's Allow the server issues a one-time code ({@link #issue}), which the app
 * exchanges for a bearer token ({@link #exchange}). {@link AppLoginApi} serves it over HTTP.
 *
 * <p>The server is its own authorization server for its own apps only: one fixed client
 * ({@value #CLIENT_ID}, no secret) and fixed redirects ({@link #validRedirectUri}). A code is 256
 * random bits stored as its SHA-256 ({@code oauth_codes.code_hash}), valid {@link #CODE_TTL_MS}
 * (expired from exactly 60 s on), single use, and bound to the user, the client, the exact
 * redirect and the S256 challenge. A second use of a code fails and revokes the token its first use
 * issued (RFC 6749 §4.1.2). Expired codes are swept ({@link #sweep}) a while after they expire, so a
 * late second use still revokes.
 */
public final class AppLogin {
    /** The apps' client id, the only one. */
    public static final String CLIENT_ID = "togethertunes-app";
    /** How long a code is valid. */
    public static final long CODE_TTL_MS = 60_000;
    /** Used codes are kept this long after they expire (so a late reuse still revokes), then swept. */
    public static final long SWEEP_GRACE_MS = 10 * 60_000;
    /** The device name when the app sends none. */
    public static final String DEFAULT_DEVICE_NAME = "TogetherTunes app";
    /** Longest device name, in code points. */
    public static final int DEVICE_NAME_MAX = 64;
    /** Longest {@code state}. */
    public static final int STATE_MAX = 512;
    /** The custom-scheme redirect of the mobile apps. */
    public static final String APP_SCHEME_REDIRECT = "togethertunes://auth/callback";
    /** The apps' custom URL scheme. */
    public static final String APP_SCHEME = "togethertunes";
    /** The {@code audit_log} action of an app authorized (a token issued to it). */
    public static final String AUDIT_AUTHORIZED = "app.authorized";

    private static final Pattern LOOPBACK = Pattern.compile("^http://(127\\.0\\.0\\.1|\\[::1\\]):([1-9][0-9]{0,4})/callback$");
    private static final Pattern CHALLENGE = Pattern.compile("^[A-Za-z0-9_-]{43,128}$");
    private static final Pattern VERIFIER = Pattern.compile("^[A-Za-z0-9._~-]{43,128}$");
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private final Database db;
    private final Clock clock;
    private final DeviceLogin device;

    /**
     * A valid authorization request (the {@code /authorize} query).
     *
     * @param state      the app's state, or {@code null} when it sent none
     * @param deviceName cleaned ({@link #cleanDeviceName}), never {@code null}
     */
    public record AuthorizeRequest(String clientId, String redirectUri, String codeChallenge, String state,
                                   String deviceName) {
        @Override
        public String toString() {
            return "AuthorizeRequest[clientId=" + clientId + ", redirectUri=" + redirectUri + ", deviceName="
                    + deviceName + "]";
        }
    }

    /** A successful exchange: the new bearer session, for the user, labelled with the device name. */
    public record Exchanged(String userId, Sessions.Created session, String deviceName) {
    }

    /** An OAuth error of the token endpoint ({@code {error, error_description}}). */
    public static final class OAuthError extends Exception {
        private final int status;
        private final String error;

        public OAuthError(int status, String error, String description) {
            super(description, null, false, false);
            this.status = status;
            this.error = Objects.requireNonNull(error);
        }

        public int status() {
            return status;
        }

        public String error() {
            return error;
        }
    }

    public AppLogin(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
        this.device = new DeviceLogin(db, clock);
    }

    /** The device code fallback ({@link DeviceLogin}), sharing this database and clock. */
    public DeviceLogin device() {
        return device;
    }

    // ------------------------------------------------------------------ validation

    /**
     * Checks an authorization request's parameters ({@code response_type}, {@code client_id},
     * {@code redirect_uri}, {@code code_challenge}, {@code code_challenge_method}, {@code state},
     * {@code device_name}).
     *
     * @throws HttpError 400 with the problem's code: {@code unsupported_response_type},
     *                   {@code invalid_client}, {@code invalid_redirect_uri}, {@code invalid_code_challenge},
     *                   {@code unsupported_challenge_method}, {@code invalid_state} or
     *                   {@code invalid_device_name}
     */
    public static AuthorizeRequest validate(Map<String, String> params) {
        String responseType = params.get("response_type");
        if (!"code".equals(responseType)) {
            throw new HttpError(400, "unsupported_response_type", "response_type must be \"code\"");
        }
        String clientId = params.get("client_id");
        if (!CLIENT_ID.equals(clientId)) {
            throw new HttpError(400, "invalid_client", "Unknown client_id");
        }
        String redirectUri = params.get("redirect_uri");
        if (!validRedirectUri(redirectUri)) {
            throw new HttpError(400, "invalid_redirect_uri", "This redirect_uri is not allowed");
        }
        String method = params.get("code_challenge_method");
        if (!"S256".equals(method)) {
            throw new HttpError(400, "unsupported_challenge_method", "code_challenge_method must be S256");
        }
        String challenge = params.get("code_challenge");
        if (challenge == null || !CHALLENGE.matcher(challenge).matches()) {
            throw new HttpError(400, "invalid_code_challenge",
                    "code_challenge must be 43 to 128 base64url characters");
        }
        String state = params.get("state");
        if (state != null && !validState(state)) {
            throw new HttpError(400, "invalid_state", "state is at most " + STATE_MAX + " printable ASCII characters");
        }
        return new AuthorizeRequest(clientId, redirectUri, challenge, state, cleanDeviceName(params.get("device_name")));
    }

    /**
     * Whether {@code uri} is an allowed redirect, exactly as listed: {@code http://127.0.0.1:{port}/callback}
     * or {@code http://[::1]:{port}/callback} with a port 1 to 65535 (no {@code localhost}, RFC 8252
     * §8.3), or {@value #APP_SCHEME_REDIRECT}. No other path, no query, no fragment.
     */
    public static boolean validRedirectUri(String uri) {
        if (uri == null) {
            return false;
        }
        if (uri.equals(APP_SCHEME_REDIRECT)) {
            return true;
        }
        Matcher m = LOOPBACK.matcher(uri);
        return m.matches() && Integer.parseInt(m.group(2)) <= 65535;
    }

    private static boolean validState(String state) {
        if (state.isEmpty() || state.length() > STATE_MAX) {
            return false;
        }
        for (int i = 0; i < state.length(); i++) {
            char c = state.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    /**
     * The device name as stored: trimmed, inner whitespace collapsed, 1 to {@value #DEVICE_NAME_MAX}
     * characters without control or format characters (like display names); {@value #DEFAULT_DEVICE_NAME}
     * when missing or blank.
     *
     * @throws HttpError 400 {@code invalid_device_name}
     */
    public static String cleanDeviceName(String name) {
        String clean = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        if (clean.isEmpty()) {
            return DEFAULT_DEVICE_NAME;
        }
        int length = clean.codePointCount(0, clean.length());
        boolean ok = length <= DEVICE_NAME_MAX && clean.codePoints().noneMatch(cp -> {
            if (cp == 0x200D) {
                return false;
            }
            int type = Character.getType(cp);
            return type == Character.CONTROL || type == Character.FORMAT || type == Character.UNASSIGNED
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
        });
        if (!ok) {
            throw new HttpError(400, "invalid_device_name", "device_name is 1 to " + DEVICE_NAME_MAX
                    + " characters, without control characters");
        }
        return clean;
    }

    /** The S256 challenge of a verifier: {@code BASE64URL(SHA256(ASCII(verifier)))} (RFC 7636 §4.2). */
    public static String s256(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return B64URL.encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 is always available", e);
        }
    }

    /** Whether {@code verifier} matches {@code challenge}, compared in constant time. */
    public static boolean verifierMatches(String verifier, String challenge) {
        if (verifier == null || challenge == null || !VERIFIER.matcher(verifier).matches()) {
            return false;
        }
        return MessageDigest.isEqual(s256(verifier).getBytes(StandardCharsets.US_ASCII),
                challenge.getBytes(StandardCharsets.US_ASCII));
    }

    // ------------------------------------------------------------------ codes

    /** Issues a code for {@code userId}, bound to the request; returns the code (never stored). */
    public String issue(String userId, AuthorizeRequest request) throws SQLException {
        String code = Tokens.newToken();
        long now = EpochMs.now(clock);
        db.write(c -> {
            sweep(c, now);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO oauth_codes (id, code_hash, user_id, client_id, redirect_uri, code_challenge, device_name,"
                            + " created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, UuidV7.newId());
                ps.setString(2, Tokens.hash(code));
                ps.setString(3, userId);
                ps.setString(4, request.clientId());
                ps.setString(5, request.redirectUri());
                ps.setString(6, request.codeChallenge());
                ps.setString(7, request.deviceName());
                ps.setLong(8, now);
                ps.setLong(9, now + CODE_TTL_MS);
                ps.executeUpdate();
            }
            return null;
        });
        return code;
    }

    /** What an exchange found (decided in the transaction, thrown after it so a revocation commits). */
    private sealed interface Outcome {
    }

    private record Ok(Exchanged exchanged) implements Outcome {
    }

    private record Failed(OAuthError error) implements Outcome {
    }

    /**
     * Exchanges a code for a bearer token: the code must exist, be unused and unexpired, match the
     * client, the redirect and the verifier, and its user must be enabled. Consumes it and creates the
     * session in one transaction. A code that was used already revokes the session its first use
     * created.
     *
     * @throws OAuthError {@code 400 invalid_request} (a parameter missing), {@code 401 invalid_client}
     *                    (not the apps' client id), {@code 400 invalid_grant} (anything about the code)
     */
    public Exchanged exchange(String code, String redirectUri, String clientId, String verifier, String userAgent,
                              String ip) throws SQLException, OAuthError {
        if (code == null || code.isEmpty() || redirectUri == null || redirectUri.isEmpty() || verifier == null
                || verifier.isEmpty()) {
            throw new OAuthError(400, "invalid_request", "code, redirect_uri, client_id and code_verifier are required");
        }
        if (!CLIENT_ID.equals(clientId)) {
            throw new OAuthError(401, "invalid_client", "Unknown client_id");
        }
        if (!Tokens.isWellFormed(code)) {
            throw grant("Unknown code");
        }
        String hash = Tokens.hash(code);
        long now = EpochMs.now(clock);
        Outcome outcome = db.write(c -> {
            String id;
            String userId;
            String boundClient;
            String boundRedirect;
            String challenge;
            String deviceName;
            long expiresAt;
            boolean used;
            String issuedSession;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, user_id, client_id, redirect_uri, code_challenge, device_name, expires_at, used_at, session_id"
                            + " FROM oauth_codes WHERE code_hash = ?")) {
                ps.setString(1, hash);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new Failed(grant("Unknown code"));
                    }
                    id = rs.getString(1);
                    userId = rs.getString(2);
                    boundClient = rs.getString(3);
                    boundRedirect = rs.getString(4);
                    challenge = rs.getString(5);
                    deviceName = rs.getString(6);
                    expiresAt = rs.getLong(7);
                    rs.getLong(8);
                    used = !rs.wasNull();
                    issuedSession = rs.getString(9);
                }
            }
            if (used) {
                // RFC 6749 §4.1.2: a code used twice revokes what its first use issued.
                if (issuedSession != null) {
                    Sessions.delete(c, issuedSession);
                }
                return new Failed(grant("This code was used already"));
            }
            if (now >= expiresAt) {
                return new Failed(grant("This code expired"));
            }
            if (!boundClient.equals(clientId)) {
                return new Failed(grant("This code was issued to another client"));
            }
            if (!boundRedirect.equals(redirectUri)) {
                return new Failed(grant("redirect_uri does not match the authorization request"));
            }
            if (!verifierMatches(verifier, challenge)) {
                return new Failed(grant("code_verifier does not match the code challenge"));
            }
            if (!userEnabled(c, userId)) {
                return new Failed(grant("The account is disabled"));
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE oauth_codes SET used_at = ? WHERE id = ? AND used_at IS NULL")) {
                ps.setLong(1, now);
                ps.setString(2, id);
                if (ps.executeUpdate() == 0) {
                    return new Failed(grant("This code was used already"));
                }
            }
            Sessions.Created session = new Sessions(db, clock).create(c, userId, Actor.Via.BEARER, userAgent, ip,
                    deviceName, boundClient);
            try (PreparedStatement ps = c.prepareStatement("UPDATE oauth_codes SET session_id = ? WHERE id = ?")) {
                ps.setString(1, session.sessionId());
                ps.setString(2, id);
                ps.executeUpdate();
            }
            return new Ok(new Exchanged(userId, session, deviceName));
        });
        return switch (outcome) {
            case Ok ok -> ok.exchanged();
            case Failed failed -> throw failed.error();
        };
    }

    private static OAuthError grant(String description) {
        return new OAuthError(400, "invalid_grant", description);
    }

    static boolean userEnabled(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM users WHERE id = ? AND disabled = 0 AND deleted_at IS NULL")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Deletes the codes that expired more than {@link #SWEEP_GRACE_MS} ago, and the device codes
     * ({@link DeviceLogin#sweep}); how many.
     */
    public int sweep() throws SQLException {
        long now = EpochMs.now(clock);
        return db.write(c -> sweep(c, now)) + device.sweep();
    }

    private static int sweep(Connection c, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM oauth_codes WHERE expires_at <= ?")) {
            ps.setLong(1, now - SWEEP_GRACE_MS);
            return ps.executeUpdate();
        }
    }
}
