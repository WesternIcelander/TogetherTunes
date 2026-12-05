package io.siggi.togethertunes.auth;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import io.siggi.togethertunes.db.PostgresDialect;
import io.siggi.togethertunes.http.HttpError;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A user's own preferences ({@code user_settings}, {@code docs/ui.md#existing-features-in-the-new-ui},
 * {@code GET}/{@code PATCH /api/me/settings}). Stored on the server so they follow the account
 * to every browser; the client applies them.
 *
 * <ul>
 *   <li>{@code doubleClickAlone}: {@code "play"} (default: play immediately) or {@code "queue"}
 *       (add to the queue): what double-clicking a song does while the user is alone.</li>
 *   <li>{@code webAudio}: {@code "auto"} (default), {@code "on"} or {@code "off"}: whether the
 *       player plays through Web Audio (the client decides what Auto does).</li>
 *   <li>{@code debug}: {@code false} (default) or {@code true}: debug mode (e.g. the Send
 *       diagnostics button).</li>
 *   <li>{@code theme}: {@code "system"} (default: follow the system's light/dark scheme),
 *       {@code "light"} or {@code "dark"}: the Appearance preference.</li>
 *   <li>{@code accent}: {@code "default"} (default: today's link blues) or a colour (below): the accent
 *       colour.</li>
 *   <li>{@code heartLiked}: {@code "pink"} (default), {@code "text"}, {@code "accent"} or a colour: the
 *       filled heart; {@code heartUnliked}: the same options, default {@code "text"}: the empty heart.</li>
 *   <li>{@code logo}: {@code "default"} (the colour logo) or {@code "flat"} (the flat logo in the accent
 *       colour).</li>
 * </ul>
 * A colour is {@code {"mode":"simple","h":0–359,"s":0–100}} (the client derives each scheme's lightness,
 * {@code docs/api.md#user-settings}) or {@code {"mode":"advanced","light":{"h":…,"s":…,"b":…},"dark":{…}}}
 * (hue 0–359, saturation and brightness 0–100, HSB, used as given). Numbers are integers; no other keys.
 * A user without a row has the defaults. The row stores only the keys the user set; a stored value
 * that is missing or not understood (e.g. an option removed later) reads as the default.
 * {@link #patch} is all or nothing: an unknown key is {@code 400 unknown_setting}, a bad value
 * {@code 400 invalid_setting}, and nothing is saved then.
 */
public final class UserSettings {
    public static final String DOUBLE_CLICK_ALONE = "doubleClickAlone";
    public static final String WEB_AUDIO = "webAudio";
    public static final String DEBUG = "debug";
    public static final String THEME = "theme";
    public static final String ACCENT = "accent";
    public static final String HEART_LIKED = "heartLiked";
    public static final String HEART_UNLIKED = "heartUnliked";
    public static final String LOGO = "logo";

    /**
     * "Play on several devices at once" ({@code docs/ui.md} "Play on several devices"): stored in the
     * same row, but not one of the preferences of {@code GET}/{@code PATCH /api/me/settings}; the
     * WebSocket's {@code sound.multi} sets it ({@link #multiOutput}, {@link #setMultiOutput}).
     */
    public static final String MULTI_OUTPUT = "multiOutput";

    private static final List<String> KEYS = List.of(DOUBLE_CLICK_ALONE, WEB_AUDIO, DEBUG, THEME, ACCENT, HEART_LIKED,
            HEART_UNLIKED, LOGO);
    /** The keys a row keeps: the preferences and {@link #MULTI_OUTPUT}. */
    private static final List<String> STORED_KEYS = List.of(DOUBLE_CLICK_ALONE, WEB_AUDIO, DEBUG, THEME, ACCENT,
            HEART_LIKED, HEART_UNLIKED, LOGO, MULTI_OUTPUT);

    private static final List<String> DOUBLE_CLICK_VALUES = List.of("play", "queue");
    private static final List<String> WEB_AUDIO_VALUES = List.of("auto", "on", "off");
    private static final List<String> THEME_VALUES = List.of("system", "light", "dark");
    private static final List<String> ACCENT_VALUES = List.of("default");
    private static final List<String> HEART_VALUES = List.of("text", "pink", "accent");
    private static final List<String> LOGO_VALUES = List.of("default", "flat");

    /**
     * The effective preferences. {@code accent}, {@code heartLiked} and {@code heartUnliked} are a
     * string option or a colour object, in their canonical form (see {@link #colour}).
     */
    public record Prefs(String doubleClickAlone, String webAudio, boolean debug, String theme,
                        JsonElement accent, JsonElement heartLiked, JsonElement heartUnliked, String logo) {
        public static final Prefs DEFAULTS = new Prefs("play", "auto", false, "system");

        public Prefs {
            Objects.requireNonNull(doubleClickAlone);
            Objects.requireNonNull(webAudio);
            Objects.requireNonNull(theme);
            Objects.requireNonNull(accent);
            Objects.requireNonNull(heartLiked);
            Objects.requireNonNull(heartUnliked);
            Objects.requireNonNull(logo);
        }

        /** The first four preferences; the colours and the logo at their defaults. */
        public Prefs(String doubleClickAlone, String webAudio, boolean debug, String theme) {
            this(doubleClickAlone, webAudio, debug, theme, new JsonPrimitive("default"), new JsonPrimitive("pink"),
                    new JsonPrimitive("text"), "default");
        }

        /** The API form: every key, defaults included. */
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put(DOUBLE_CLICK_ALONE, doubleClickAlone);
            m.put(WEB_AUDIO, webAudio);
            m.put(DEBUG, debug);
            m.put(THEME, theme);
            m.put(ACCENT, accent.deepCopy());
            m.put(HEART_LIKED, heartLiked.deepCopy());
            m.put(HEART_UNLIKED, heartUnliked.deepCopy());
            m.put(LOGO, logo);
            return m;
        }
    }

    private final Database db;
    private final Clock clock;

    public UserSettings(Database db) {
        this(db, Clock.systemUTC());
    }

    public UserSettings(Database db, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The user's preferences, the defaults when they never changed any. */
    public Prefs get(String userId) throws SQLException {
        return effective(db.read(c -> stored(c, userId, false)));
    }

    /**
     * Sets the keys in {@code changes} (others keep their value) and returns the result. An empty
     * object changes nothing.
     *
     * @throws HttpError {@code 400 unknown_setting}, {@code 400 invalid_setting}
     */
    public Prefs patch(String userId, JsonObject changes) throws SQLException {
        Objects.requireNonNull(userId);
        JsonObject valid = validate(changes);
        if (valid.isEmpty()) {
            return get(userId);
        }
        return effective(store(userId, valid));
    }

    /** Whether the user turned on "Play on several devices at once" (off by default). */
    public boolean multiOutput(String userId) throws SQLException {
        Boolean b = bool(db.read(c -> stored(c, userId, false)).get(MULTI_OUTPUT));
        return b != null && b;
    }

    /** Turns "Play on several devices at once" on or off for the user. */
    public void setMultiOutput(String userId, boolean enabled) throws SQLException {
        Objects.requireNonNull(userId);
        JsonObject change = new JsonObject();
        change.addProperty(MULTI_OUTPUT, enabled);
        store(userId, change);
    }

    /** Sets the (valid) keys of {@code valid} in the user's row; returns what the row holds now. */
    private JsonObject store(String userId, JsonObject valid) throws SQLException {
        return db.write(c -> {
            // Make sure the row exists, then lock it (PostgreSQL), so concurrent patches of
            // different keys don't lose each other's change.
            try (PreparedStatement ps = c.prepareStatement(db.dialect().upsert("user_settings",
                    List.of("user_id", "settings_json", "updated_at"), List.of("user_id"), List.of()))) {
                ps.setString(1, userId);
                ps.setString(2, "{}");
                ps.setLong(3, EpochMs.now(clock));
                ps.executeUpdate();
            }
            JsonObject stored = stored(c, userId, true);
            for (Map.Entry<String, JsonElement> e : valid.entrySet()) {
                stored.add(e.getKey(), e.getValue());
            }
            // Keep only the keys this version knows (drops leftovers of removed settings).
            JsonObject keep = new JsonObject();
            for (String key : STORED_KEYS) {
                if (stored.has(key)) {
                    keep.add(key, stored.get(key));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE user_settings SET settings_json = ?, updated_at = ? WHERE user_id = ?")) {
                ps.setString(1, keep.toString());
                ps.setLong(2, EpochMs.now(clock));
                ps.setString(3, userId);
                ps.executeUpdate();
            }
            return keep;
        });
    }

    // ------------------------------------------------------------- internals

    private JsonObject stored(Connection c, String userId, boolean lock) throws SQLException {
        String sql = "SELECT settings_json FROM user_settings WHERE user_id = ?"
                + (lock && db.dialect() instanceof PostgresDialect ? " FOR UPDATE" : "");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new JsonObject();
                }
                return parse(rs.getString(1));
            }
        }
    }

    private static JsonObject parse(String json) {
        try {
            JsonElement e = json == null ? null : JsonParser.parseString(json);
            return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (JsonParseException e) {
            return new JsonObject();
        }
    }

    /** The stored keys over the defaults; anything not understood is the default. */
    static Prefs effective(JsonObject stored) {
        Prefs d = Prefs.DEFAULTS;
        String doubleClick = choice(stored.get(DOUBLE_CLICK_ALONE), DOUBLE_CLICK_VALUES);
        String webAudio = choice(stored.get(WEB_AUDIO), WEB_AUDIO_VALUES);
        Boolean debug = bool(stored.get(DEBUG));
        String theme = choice(stored.get(THEME), THEME_VALUES);
        JsonElement accent = optionOrColour(stored.get(ACCENT), ACCENT_VALUES);
        JsonElement heartLiked = optionOrColour(stored.get(HEART_LIKED), HEART_VALUES);
        JsonElement heartUnliked = optionOrColour(stored.get(HEART_UNLIKED), HEART_VALUES);
        String logo = choice(stored.get(LOGO), LOGO_VALUES);
        return new Prefs(doubleClick == null ? d.doubleClickAlone() : doubleClick,
                webAudio == null ? d.webAudio() : webAudio,
                debug == null ? d.debug() : debug,
                theme == null ? d.theme() : theme,
                accent == null ? d.accent() : accent,
                heartLiked == null ? d.heartLiked() : heartLiked,
                heartUnliked == null ? d.heartUnliked() : heartUnliked,
                logo == null ? d.logo() : logo);
    }

    /** Checks every key and value of a patch; returns them (a {@code null} value is invalid). */
    static JsonObject validate(JsonObject changes) {
        if (changes == null) {
            throw new HttpError(400, "invalid_json", "Expected a JSON object");
        }
        JsonObject valid = new JsonObject();
        for (Map.Entry<String, JsonElement> e : changes.entrySet()) {
            String key = e.getKey();
            JsonElement value = e.getValue();
            switch (key) {
                case DOUBLE_CLICK_ALONE -> requireChoice(key, value, DOUBLE_CLICK_VALUES);
                case WEB_AUDIO -> requireChoice(key, value, WEB_AUDIO_VALUES);
                case THEME -> requireChoice(key, value, THEME_VALUES);
                case LOGO -> requireChoice(key, value, LOGO_VALUES);
                case ACCENT, HEART_LIKED, HEART_UNLIKED -> {
                    List<String> options = key.equals(ACCENT) ? ACCENT_VALUES : HEART_VALUES;
                    JsonElement canonical = optionOrColour(value, options);
                    if (canonical == null) {
                        throw new HttpError(400, "invalid_setting", key + " must be one of "
                                + String.join(", ", options) + ", or a colour");
                    }
                    valid.add(key, canonical);
                    continue;
                }
                case DEBUG -> {
                    if (bool(value) == null) {
                        throw new HttpError(400, "invalid_setting", key + " must be true or false");
                    }
                }
                default -> throw new HttpError(400, "unknown_setting", "Unknown setting: " + key);
            }
            valid.add(key, value);
        }
        return valid;
    }

    private static void requireChoice(String key, JsonElement value, List<String> options) {
        if (choice(value, options) == null) {
            throw new HttpError(400, "invalid_setting", key + " must be one of " + String.join(", ", options));
        }
    }

    /** One of {@code options} (as a string) or a colour in its canonical form; null when neither. */
    private static JsonElement optionOrColour(JsonElement value, List<String> options) {
        String option = choice(value, options);
        if (option != null) {
            return new JsonPrimitive(option);
        }
        return colour(value);
    }

    /**
     * A colour in its canonical form (keys in a fixed order, integer numbers), or null when
     * {@code value} isn't one: {@code {"mode":"simple","h","s"}} or
     * {@code {"mode":"advanced","light":{"h","s","b"},"dark":{"h","s","b"}}}, no other keys.
     */
    static JsonObject colour(JsonElement value) {
        if (!(value instanceof JsonObject o) || !(o.get("mode") instanceof JsonPrimitive mode) || !mode.isString()) {
            return null;
        }
        JsonObject out = new JsonObject();
        switch (mode.getAsString()) {
            case "simple" -> {
                if (o.size() != 3) {
                    return null;
                }
                Integer h = integer(o.get("h"), 359);
                Integer sat = integer(o.get("s"), 100);
                if (h == null || sat == null) {
                    return null;
                }
                out.addProperty("mode", "simple");
                out.addProperty("h", h);
                out.addProperty("s", sat);
            }
            case "advanced" -> {
                if (o.size() != 3) {
                    return null;
                }
                JsonObject light = hsb(o.get("light"));
                JsonObject dark = hsb(o.get("dark"));
                if (light == null || dark == null) {
                    return null;
                }
                out.addProperty("mode", "advanced");
                out.add("light", light);
                out.add("dark", dark);
            }
            default -> {
                return null;
            }
        }
        return out;
    }

    private static JsonObject hsb(JsonElement value) {
        if (!(value instanceof JsonObject o) || o.size() != 3) {
            return null;
        }
        Integer h = integer(o.get("h"), 359);
        Integer sat = integer(o.get("s"), 100);
        Integer b = integer(o.get("b"), 100);
        if (h == null || sat == null || b == null) {
            return null;
        }
        JsonObject out = new JsonObject();
        out.addProperty("h", h);
        out.addProperty("s", sat);
        out.addProperty("b", b);
        return out;
    }

    /** A whole JSON number from 0 to {@code max}, else null. */
    private static Integer integer(JsonElement value, int max) {
        if (!(value instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        java.math.BigDecimal d;
        try {
            d = p.getAsBigDecimal();
        } catch (NumberFormatException e) {
            return null;
        }
        if (d.signum() < 0 || d.compareTo(java.math.BigDecimal.valueOf(max)) > 0) {
            return null;
        }
        try {
            return d.intValueExact();
        } catch (ArithmeticException e) {
            return null; // not whole
        }
    }

    private static String choice(JsonElement value, List<String> options) {
        if (value instanceof JsonPrimitive p && p.isString() && options.contains(p.getAsString())) {
            return p.getAsString();
        }
        return null;
    }

    private static Boolean bool(JsonElement value) {
        if (value instanceof JsonPrimitive p && p.isBoolean()) {
            return p.getAsBoolean();
        }
        return null;
    }
}
