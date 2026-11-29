package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.ingest.ToolException;
import io.siggi.togethertunes.ingest.Tools;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Users' profile pictures ({@code docs/data-model.md#users}, {@code docs/api.md#profile-pictures}).
 *
 * <p>A picture is a {@value #SIZE}×{@value #SIZE} JPEG at {@code <data>/avatars/<userId>.jpg},
 * always made by the server: the page sends the square it cropped as a PNG, ffmpeg decodes it
 * (forced to the PNG decoder, so nothing else in the upload is ever parsed), scales it, flattens any
 * transparency onto a neutral grey and writes the JPEG, which replaces the old file by an atomic
 * rename. {@code users.avatar_version} (epoch ms of the change, {@code NULL}: no picture) is part of
 * the served URL ({@link #url}), so a new picture is a new URL and the old one can be cached for good.
 * Guests have none.
 */
public final class Avatars {
    private static final System.Logger LOG = System.getLogger(Avatars.class.getName());

    /** The largest upload accepted (the page sends at most 512×512). */
    public static final long MAX_BYTES = 4L * 1024 * 1024;
    /** The stored picture's width and height. */
    public static final int SIZE = 256;
    /** The largest width/height of an upload (anything bigger isn't decoded). */
    public static final int MAX_SOURCE = 2048;
    /** The colour transparent parts become. */
    static final String BACKGROUND = "0x808080";

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] IHDR = {'I', 'H', 'D', 'R'};

    private final Database db;
    private final Path dir;
    private final Path tmp;
    private final Tools tools;
    private final Clock clock;
    private volatile Consumer<String> changed = userId -> { };

    /**
     * @param dir   {@code <data>/avatars} (made on the first picture)
     * @param tmp   where uploads wait while they are re-encoded ({@code <data>/tmp})
     */
    public Avatars(Database db, Path dir, Path tmp, Tools tools, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.dir = Objects.requireNonNull(dir);
        this.tmp = Objects.requireNonNull(tmp);
        this.tools = Objects.requireNonNull(tools);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Told the user id after a picture was set or removed (rooms send their people again). */
    public void onChange(Consumer<String> listener) {
        this.changed = Objects.requireNonNull(listener);
    }

    /** The served URL of a picture. */
    public static String url(String userId, long version) {
        return "/avatars/" + userId + ".jpg?v=" + version;
    }

    /** The picture's file; {@code userId} must be a valid UUIDv7 (checked, never trusted). */
    public Path file(String userId) {
        if (!UuidV7.isValid(userId)) {
            throw new IllegalArgumentException("Not a user id: " + userId);
        }
        return dir.resolve(userId + ".jpg");
    }

    /** The user's picture version, or {@code null} without one (or for an unknown user). */
    public Long version(String userId) throws SQLException {
        return db.read(c -> version(c, userId));
    }

    /** {@link #version(String)} inside a running transaction. */
    public static Long version(Connection c, String userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT avatar_version FROM users WHERE id = ?")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long v = rs.getLong(1);
                return rs.wasNull() ? null : v;
            }
        }
    }

    /** Whether a user with this id exists (disabled ones too, not deleted ones). */
    public boolean userExists(String userId) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM users WHERE id = ? AND deleted_at IS NULL")) {
                ps.setString(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    /** The user's picture URL, or {@code null} without one. */
    public String urlOf(String userId) throws SQLException {
        Long v = version(userId);
        return v == null ? null : url(userId, v);
    }

    /** The picture URLs of those of {@code userIds} that have one. */
    public static Map<String, String> urls(Connection c, Collection<String> userIds) throws SQLException {
        Map<String, String> out = new HashMap<>();
        List<String> all = new ArrayList<>(userIds);
        for (int i = 0; i < all.size(); i += 200) {
            List<String> chunk = all.subList(i, Math.min(all.size(), i + 200));
            StringBuilder sql = new StringBuilder("SELECT id, avatar_version FROM users WHERE avatar_version IS NOT NULL"
                    + " AND id IN (");
            for (int j = 0; j < chunk.size(); j++) {
                sql.append(j == 0 ? "?" : ", ?");
            }
            sql.append(')');
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                for (int j = 0; j < chunk.size(); j++) {
                    ps.setString(j + 1, chunk.get(j));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(rs.getString(1), url(rs.getString(1), rs.getLong(2)));
                    }
                }
            }
        }
        return out;
    }

    /**
     * Makes {@code png} (the page's cropped square) the user's picture: checks it, re-encodes it and
     * records the new version. The upload itself is never stored.
     *
     * @return the new picture's URL
     * @throws HttpError {@code 422 bad_image} (not a PNG, too big in pixels, or it doesn't decode),
     *                   {@code 422 not_square}, {@code 404 user_not_found}
     */
    public String store(String userId, Path png) throws IOException, SQLException, InterruptedException {
        Path target = file(userId);
        int[] size = pngSize(png);
        if (size == null) {
            throw badImage("Send the picture as a PNG image");
        }
        if (size[0] < 1 || size[1] < 1 || size[0] > MAX_SOURCE || size[1] > MAX_SOURCE) {
            throw badImage("The picture must be between 1 and " + MAX_SOURCE + " pixels wide");
        }
        if (size[0] != size[1]) {
            throw new HttpError(422, "not_square", "The picture must be square");
        }
        Files.createDirectories(dir);
        Path out = dir.resolve("." + userId + "-" + UUID.randomUUID() + ".jpg");
        try {
            try {
                tools.ffmpeg(encodeArgs(png, out)).timeout(Duration.ofMinutes(1)).run();
            } catch (ToolException e) {
                if (e.kind() == ToolException.Kind.NOT_AVAILABLE || e.kind() == ToolException.Kind.START_FAILED) {
                    throw new IOException("ffmpeg isn't available for profile pictures", e);
                }
                LOG.log(System.Logger.Level.INFO, "profile picture of " + userId + " not usable: " + e.getMessage());
                throw badImage("The picture couldn't be read");
            }
            if (!Files.isRegularFile(out) || Files.size(out) == 0) {
                throw badImage("The picture couldn't be read");
            }
            Files.move(out, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            long version = EpochMs.now(clock);
            boolean known = db.write(c -> {
                Long old = version(c, userId);
                // Never the same version twice (two changes within one millisecond).
                long v = old != null && old >= version ? old + 1 : version;
                try (PreparedStatement ps = c.prepareStatement("UPDATE users SET avatar_version = ? WHERE id = ?")) {
                    ps.setLong(1, v);
                    ps.setString(2, userId);
                    return ps.executeUpdate() == 1;
                }
            });
            if (!known) {
                Files.deleteIfExists(target);
                throw new HttpError(404, "user_not_found", "No such user");
            }
        } finally {
            Files.deleteIfExists(out);
        }
        String url = urlOf(userId);
        changed.accept(userId);
        return url;
    }

    /** Removes the user's picture; whether there was one. */
    public boolean remove(String userId) throws IOException, SQLException {
        Path target = file(userId);
        boolean had = db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE users SET avatar_version = NULL WHERE id = ? AND avatar_version IS NOT NULL")) {
                ps.setString(1, userId);
                return ps.executeUpdate() == 1;
            }
        });
        boolean file = Files.deleteIfExists(target);
        if (had || file) {
            changed.accept(userId);
        }
        return had;
    }

    /**
     * The served file of {@code userId}: {@code null} when the id isn't a user id, the user has no
     * picture or the file is missing.
     */
    public Path served(String userId) {
        if (!UuidV7.isValid(userId)) {
            return null;
        }
        Path f = file(userId);
        return Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? f : null;
    }

    /** A temp file for an upload in {@code <data>/tmp}. */
    Path newUploadFile() throws IOException {
        Files.createDirectories(tmp);
        return Files.createTempFile(tmp, "avatar-upload-", ".png");
    }

    /** ffmpeg's arguments: decode the PNG only, scale, flatten onto {@link #BACKGROUND}, JPEG at quality ~85. */
    static List<String> encodeArgs(Path png, Path out) {
        return List.of("-loglevel", "error", "-y", "-f", "png_pipe", "-i", png.toString(),
                "-filter_complex", "color=c=" + BACKGROUND + ":s=" + SIZE + "x" + SIZE + "[bg];"
                        + "[0:v]scale=" + SIZE + ":" + SIZE + ":flags=lanczos,format=rgba[fg];"
                        + "[bg][fg]overlay=shortest=1:format=auto,format=yuvj420p[out]",
                "-map", "[out]", "-frames:v", "1", "-q:v", "3", "-f", "image2", "-update", "1", out.toString());
    }

    /** Width and height from a PNG's header, or {@code null} if it isn't a PNG. */
    static int[] pngSize(Path file) throws IOException {
        byte[] head;
        try (InputStream in = Files.newInputStream(file)) {
            head = in.readNBytes(24);
        }
        if (head.length < 24 || !Arrays.equals(head, 0, 8, PNG, 0, 8) || !Arrays.equals(head, 12, 16, IHDR, 0, 4)) {
            return null;
        }
        return new int[] {readInt(head, 16), readInt(head, 20)};
    }

    private static int readInt(byte[] b, int at) {
        return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }

    private static HttpError badImage(String message) {
        return new HttpError(422, "bad_image", message);
    }
}
