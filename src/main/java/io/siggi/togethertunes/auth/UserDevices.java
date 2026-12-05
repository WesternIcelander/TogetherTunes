package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.http.HttpError;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;

/**
 * The names users give their devices ({@code user_devices}; {@code docs/ui.md} "Play on several
 * devices", {@code docs/api.md}: {@code PUT /api/me/devices/{deviceId}}). A device is a browser
 * profile or an app install, named by the random device id it sends with the WebSocket
 * {@code join}. Only named devices have a row; resetting the name deletes it. The row's
 * {@code last_seen_at} moves when the device joins (at most once a day), and {@link #sweep}
 * deletes rows unseen for {@value #UNUSED_DAYS} days. The rows go with the account
 * ({@link Users#tombstone}, and {@code ON DELETE CASCADE}). No IP address or user agent.
 */
public final class UserDevices {
    /** Longest device name, in characters (code points). */
    public static final int NAME_MAX = 40;
    /** Rows not seen for this long are swept. */
    public static final int UNUSED_DAYS = 180;

    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private final Database db;
    private final Clock clock;

    public UserDevices(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * A name as stored: trimmed, inner whitespace collapsed, 1 to {@value #NAME_MAX} characters
     * without control or format characters (like display names); {@code null} when blank.
     *
     * @throws HttpError {@code 400 invalid_name}
     */
    public static String cleanName(String name) {
        String clean = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.codePointCount(0, clean.length()) > NAME_MAX || clean.codePoints().anyMatch(UserDevices::bad)) {
            throw new HttpError(400, "invalid_name", "A device name is 1 to " + NAME_MAX
                    + " characters, without control characters");
        }
        return clean;
    }

    /**
     * An app's own name for its device ({@code deviceName} of the {@code join}) as kept: like
     * {@link #cleanName}, but leniently: unwanted characters are dropped and a long name is cut to
     * {@value #NAME_MAX} characters; {@code null} when nothing is left.
     */
    public static String cleanClientName(String name) {
        if (name == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        name.codePoints().filter(cp -> !bad(cp)).forEach(sb::appendCodePoint);
        String clean = sb.toString().strip().replaceAll("\\s+", " ");
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.codePointCount(0, clean.length()) > NAME_MAX) {
            clean = clean.substring(0, clean.offsetByCodePoints(0, NAME_MAX)).strip();
        }
        return clean;
    }

    private static boolean bad(int cp) {
        if (cp == 0x200D) {
            return false; // zero-width joiner (emoji)
        }
        int type = Character.getType(cp);
        return type == Character.CONTROL || type == Character.FORMAT || type == Character.UNASSIGNED
                || type == Character.PRIVATE_USE || type == Character.SURROGATE
                || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
    }

    /**
     * Names device {@code deviceId} of {@code userId} ({@code name} already cleaned; {@code null}
     * resets it).
     */
    public void rename(String userId, String deviceId, String name) throws SQLException {
        long now = EpochMs.now(clock);
        db.write(c -> {
            if (name == null) {
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM user_devices WHERE user_id = ? AND device_id = ?")) {
                    ps.setString(1, userId);
                    ps.setString(2, deviceId);
                    ps.executeUpdate();
                }
                return null;
            }
            try (PreparedStatement ps = c.prepareStatement(db.dialect().upsert("user_devices",
                    List.of("user_id", "device_id", "name", "updated_at", "last_seen_at"),
                    List.of("user_id", "device_id"), List.of("name", "updated_at", "last_seen_at")))) {
                ps.setString(1, userId);
                ps.setString(2, deviceId);
                ps.setString(3, name);
                ps.setLong(4, now);
                ps.setLong(5, now);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * The name of device {@code deviceId} of {@code userId}, or {@code null}; marks the row seen
     * (at most once a day).
     */
    public String seen(String userId, String deviceId) throws SQLException {
        long now = EpochMs.now(clock);
        Object[] row = db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT name, last_seen_at FROM user_devices WHERE user_id = ? AND device_id = ?")) {
                ps.setString(1, userId);
                ps.setString(2, deviceId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new Object[] {rs.getString(1), rs.getLong(2)} : null;
                }
            }
        });
        if (row == null) {
            return null;
        }
        if (now - (Long) row[1] >= DAY_MS) {
            db.write(c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE user_devices SET last_seen_at = ? WHERE user_id = ? AND device_id = ?")) {
                    ps.setLong(1, now);
                    ps.setString(2, userId);
                    ps.setString(3, deviceId);
                    ps.executeUpdate();
                }
                return null;
            });
        }
        return (String) row[0];
    }

    /** Deletes the rows not seen for {@value #UNUSED_DAYS} days; returns how many. */
    public int sweep() throws SQLException {
        long cutoff = EpochMs.now(clock) - UNUSED_DAYS * DAY_MS;
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM user_devices WHERE last_seen_at < ?")) {
                ps.setLong(1, cutoff);
                return ps.executeUpdate();
            }
        });
    }
}
