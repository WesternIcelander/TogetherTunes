package io.siggi.togethertunes.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.http.HttpError;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link UserSettings}: defaults, patches, stored values not understood, {@code multiOutput}; and the
 * device names ({@link UserDevices}), in both dialects.
 */
abstract class UserSettingsContract {
    static final long NOW = 1_800_000_000_000L;

    protected Database db;
    private UserSettings settings;
    private AuthFixtures fixtures;
    private final TestClock clock = new TestClock(NOW);

    protected abstract Database open() throws SQLException;

    @BeforeEach
    void setUp() throws SQLException {
        db = open();
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        settings = new UserSettings(db, clock);
        fixtures = new AuthFixtures(db, NOW);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private String stored(String userId) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT settings_json, updated_at FROM user_settings WHERE user_id = ?")) {
                ps.setString(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) + "@" + rs.getLong(2) : null;
                }
            }
        });
    }

    private void store(String userId, String json) throws SQLException {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO user_settings (user_id, settings_json, updated_at) VALUES (?, ?, ?)")) {
                ps.setString(1, userId);
                ps.setString(2, json);
                ps.setLong(3, NOW);
                ps.executeUpdate();
            }
            return null;
        });
    }

    @Test
    void usersWithoutARowHaveTheDefaults() throws SQLException {
        String jane = fixtures.user("jane", false);
        assertEquals(new UserSettings.Prefs("play", "auto", false, "system"), settings.get(jane));
        assertEquals(UserSettings.Prefs.DEFAULTS, settings.patch(jane, new JsonObject()));
        assertEquals(null, stored(jane), "an empty patch stores nothing");
    }

    @Test
    void patchSetsOnlyTheGivenKeysAndStoresOnlyThose() throws SQLException {
        String jane = fixtures.user("jane", false);
        String joe = fixtures.user("joe", false);
        assertEquals(new UserSettings.Prefs("queue", "auto", false, "system"),
                settings.patch(jane, json("{\"doubleClickAlone\":\"queue\"}")));
        assertEquals(json("{\"doubleClickAlone\":\"queue\"}").toString() + "@" + NOW, stored(jane));
        clock.advance(5000);
        assertEquals(new UserSettings.Prefs("queue", "on", true, "system"),
                settings.patch(jane, json("{\"webAudio\":\"on\",\"debug\":true}")));
        assertEquals(new UserSettings.Prefs("queue", "on", true, "system"), settings.get(jane));
        assertEquals(json("{\"doubleClickAlone\":\"queue\",\"webAudio\":\"on\",\"debug\":true}"),
                json(stored(jane).split("@")[0]));
        assertEquals(NOW + 5000, Long.parseLong(stored(jane).split("@")[1]));
        // Setting a key back to its default keeps it stored (explicit), still reads as the default.
        assertEquals(new UserSettings.Prefs("play", "on", false, "system"),
                settings.patch(jane, json("{\"doubleClickAlone\":\"play\",\"debug\":false}")));
        assertEquals(UserSettings.Prefs.DEFAULTS, settings.get(joe), "other users unaffected");
    }

    @Test
    void themeDefaultsToSystemAndRoundTrips() throws SQLException {
        String jane = fixtures.user("jane", false);
        assertEquals("system", settings.get(jane).theme());
        assertEquals("system", UserSettings.Prefs.DEFAULTS.toJson().get("theme"));
        for (String theme : List.of("dark", "light", "system")) {
            assertEquals(new UserSettings.Prefs("play", "auto", false, theme),
                    settings.patch(jane, json("{\"theme\":\"" + theme + "\"}")), theme);
            assertEquals(theme, settings.get(jane).theme(), theme);
        }
        assertEquals(json("{\"theme\":\"system\"}"), json(stored(jane).split("@")[0]));
        for (String bad : List.of("{\"theme\":\"Dark\"}", "{\"theme\":\"auto\"}", "{\"theme\":true}",
                "{\"theme\":null}", "{\"theme\":[\"dark\"]}")) {
            HttpError e = assertThrows(HttpError.class, () -> settings.patch(jane, json(bad)), bad);
            assertEquals("invalid_setting", e.code(), bad);
        }
        String joe = fixtures.user("joe", false);
        store(joe, "{\"theme\":\"sepia\"}");
        assertEquals("system", settings.get(joe).theme(), "a stored value not understood reads as the default");
    }

    @Test
    void coloursAndLogoDefaultValidateAndRoundTrip() throws SQLException {
        String jane = fixtures.user("jane", false);
        UserSettings.Prefs d = settings.get(jane);
        assertEquals(new com.google.gson.JsonPrimitive("default"), d.accent());
        assertEquals(new com.google.gson.JsonPrimitive("pink"), d.heartLiked());
        assertEquals(new com.google.gson.JsonPrimitive("text"), d.heartUnliked());
        assertEquals("default", d.logo());

        UserSettings.Prefs p = settings.patch(jane, json("{\"accent\":{\"s\":80,\"mode\":\"simple\",\"h\":120.0},"
                + "\"heartLiked\":\"accent\",\"heartUnliked\":{\"mode\":\"advanced\",\"dark\":{\"b\":100,\"s\":0,\"h\":0},"
                + "\"light\":{\"h\":359,\"s\":100,\"b\":0}},\"logo\":\"flat\"}"));
        // Canonical form: fixed key order, whole numbers.
        assertEquals("{\"mode\":\"simple\",\"h\":120,\"s\":80}", p.accent().toString());
        assertEquals("\"accent\"", p.heartLiked().toString());
        assertEquals("{\"mode\":\"advanced\",\"light\":{\"h\":359,\"s\":100,\"b\":0},\"dark\":{\"h\":0,\"s\":0,\"b\":100}}",
                p.heartUnliked().toString());
        assertEquals("flat", p.logo());
        assertEquals(p, settings.get(jane));
        assertEquals(new com.google.gson.Gson().toJsonTree(p.toJson()), new com.google.gson.Gson().toJsonTree(settings.get(jane).toJson()));
        for (String ok : List.of("{\"heartLiked\":\"text\"}", "{\"heartUnliked\":\"pink\"}", "{\"accent\":\"default\"}",
                "{\"logo\":\"default\"}", "{\"heartLiked\":{\"mode\":\"simple\",\"h\":0,\"s\":0}}")) {
            settings.patch(jane, json(ok));
        }
        assertEquals(new UserSettings.Prefs("play", "auto", false, "system", new com.google.gson.JsonPrimitive("default"),
                json("{\"mode\":\"simple\",\"h\":0,\"s\":0}"), new com.google.gson.JsonPrimitive("pink"), "default"),
                settings.get(jane));

        for (String bad : List.of(
                "{\"accent\":\"pink\"}", "{\"accent\":\"accent\"}", "{\"heartLiked\":\"default\"}", "{\"logo\":\"tinted\"}",
                "{\"accent\":null}", "{\"accent\":42}", "{\"logo\":true}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":360,\"s\":50}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":-1,\"s\":50}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":10,\"s\":101}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":10.5,\"s\":50}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":\"10\",\"s\":50}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":10}}",
                "{\"accent\":{\"mode\":\"simple\",\"h\":10,\"s\":50,\"b\":50}}",
                "{\"accent\":{\"mode\":\"hsl\",\"h\":10,\"s\":50}}",
                "{\"accent\":{\"h\":10,\"s\":50}}",
                "{\"heartUnliked\":{\"mode\":\"advanced\",\"light\":{\"h\":1,\"s\":2,\"b\":3}}}",
                "{\"heartUnliked\":{\"mode\":\"advanced\",\"light\":{\"h\":1,\"s\":2,\"b\":3},\"dark\":{\"h\":1,\"s\":2,\"b\":101}}}",
                "{\"heartUnliked\":{\"mode\":\"advanced\",\"light\":{\"h\":1,\"s\":2,\"b\":3},\"dark\":{\"h\":1,\"s\":2}}}",
                "{\"heartUnliked\":{\"mode\":\"advanced\",\"light\":{\"h\":1,\"s\":2,\"b\":3},\"dark\":{\"h\":1,\"s\":2,\"b\":3,\"x\":0}}}",
                "{\"heartUnliked\":{\"mode\":\"advanced\",\"light\":{\"h\":1,\"s\":2,\"b\":3},\"dark\":[1,2,3]}}")) {
            HttpError e = assertThrows(HttpError.class, () -> settings.patch(jane, json(bad)), bad);
            assertEquals("invalid_setting", e.code(), bad);
        }
        String joe = fixtures.user("joe", false);
        store(joe, "{\"accent\":{\"mode\":\"simple\",\"h\":400,\"s\":1},\"heartLiked\":\"blue\",\"logo\":\"x\"}");
        assertEquals(UserSettings.Prefs.DEFAULTS, settings.get(joe), "stored values not understood read as the defaults");
    }

    @Test
    void invalidPatchesSaveNothing() throws SQLException {
        String jane = fixtures.user("jane", false);
        for (String bad : List.of("{\"doubleClickAlone\":\"skip\"}", "{\"webAudio\":\"ON\"}", "{\"debug\":1}",
                "{\"debug\":null}", "{\"doubleClickAlone\":[\"play\"]}", "{\"debug\":true,\"webAudio\":\"x\"}")) {
            HttpError e = assertThrows(HttpError.class, () -> settings.patch(jane, json(bad)), bad);
            assertEquals(400, e.status(), bad);
            assertEquals("invalid_setting", e.code(), bad);
        }
        HttpError e = assertThrows(HttpError.class, () -> settings.patch(jane, json("{\"debug\":true,\"volume\":3}")));
        assertEquals("unknown_setting", e.code());
        assertEquals(null, stored(jane));
        assertEquals(UserSettings.Prefs.DEFAULTS, settings.get(jane));
    }

    @Test
    void storedValuesNotUnderstoodReadAsDefaultsAndAreDropped() throws SQLException {
        String jane = fixtures.user("jane", false);
        store(jane, "{\"doubleClickAlone\":\"later\",\"webAudio\":\"off\",\"debug\":\"yes\",\"oldSetting\":1}");
        assertEquals(new UserSettings.Prefs("play", "off", false, "system"), settings.get(jane));
        settings.patch(jane, json("{\"debug\":true}"));
        assertEquals(json("{\"doubleClickAlone\":\"later\",\"webAudio\":\"off\",\"debug\":true}"),
                json(stored(jane).split("@")[0]), "unknown keys go on the next save");

        String joe = fixtures.user("joe", false);
        store(joe, "not json");
        assertEquals(UserSettings.Prefs.DEFAULTS, settings.get(joe));
        assertEquals(new UserSettings.Prefs("queue", "auto", false, "system"),
                settings.patch(joe, json("{\"doubleClickAlone\":\"queue\"}")));
    }

    @Test
    void concurrentPatchesOfDifferentKeysKeepBoth() throws Exception {
        for (int round = 0; round < 5; round++) {
            String user = fixtures.user("u" + round, false);
            CountDownLatch start = new CountDownLatch(1);
            List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Thread> threads = new ArrayList<>();
            for (String patch : List.of("{\"doubleClickAlone\":\"queue\"}", "{\"webAudio\":\"off\"}", "{\"debug\":true}")) {
                threads.add(Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        settings.patch(user, json(patch));
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            start.countDown();
            for (Thread t : threads) {
                t.join();
            }
            assertEquals(List.of(), errors);
            assertEquals(new UserSettings.Prefs("queue", "off", true, "system"), settings.get(user));
        }
    }

    @Test
    void deletingTheUserDeletesTheRow() throws SQLException {
        String jane = fixtures.user("jane", false);
        settings.patch(jane, json("{\"debug\":true}"));
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE id = ?")) {
                ps.setString(1, jane);
                ps.executeUpdate();
            }
            return null;
        });
        assertEquals(null, stored(jane));
    }

    /** "Play on several devices at once": off by default, kept next to the preferences, not a PATCH key. */
    @Test
    void multiOutputIsStoredButNotAPreference() throws SQLException {
        String jane = fixtures.user("jane", false);
        assertFalse(settings.multiOutput(jane));
        settings.patch(jane, json("{\"theme\":\"dark\"}"));
        settings.setMultiOutput(jane, true);
        assertTrue(settings.multiOutput(jane));
        assertEquals("dark", settings.get(jane).theme(), "the preferences are kept");
        settings.patch(jane, json("{\"theme\":\"light\"}"));
        assertTrue(settings.multiOutput(jane), "a patch keeps it");
        assertEquals("unknown_setting", assertThrows(HttpError.class,
                () -> settings.patch(jane, json("{\"multiOutput\":true}"))).code());
        assertFalse(settings.get(jane).toJson().containsKey("multiOutput"));
        settings.setMultiOutput(jane, false);
        assertFalse(settings.multiOutput(jane));
    }

    /** Device names: set, reset (row gone), seen moves at most once a day, unused rows swept. */
    @Test
    void deviceNames() throws SQLException {
        String jane = fixtures.user("jane", false);
        String joe = fixtures.user("joe", false);
        UserDevices devices = new UserDevices(db, clock);
        assertNull(devices.seen(jane, "jane-device-1"));
        devices.rename(jane, "jane-device-1", "Desk");
        devices.rename(joe, "jane-device-1", "Joe's");
        assertEquals("Desk", devices.seen(jane, "jane-device-1"));
        devices.rename(jane, "jane-device-1", "Laptop");
        assertEquals("Laptop", devices.seen(jane, "jane-device-1"));
        devices.rename(jane, "jane-device-2", "Phone");
        devices.rename(jane, "jane-device-2", null);
        assertNull(devices.seen(jane, "jane-device-2"));
        assertEquals(2L, count("SELECT COUNT(*) FROM user_devices"));
        // 179 days later joe's device is seen, jane's isn't; a day after 180 days jane's goes
        clock.advance(179L * 86_400_000L);
        assertEquals("Joe's", devices.seen(joe, "jane-device-1"));
        assertEquals(0, devices.sweep());
        clock.advance(2L * 86_400_000L);
        assertEquals(1, devices.sweep());
        assertNull(devices.seen(jane, "jane-device-1"));
        assertEquals("Joe's", devices.seen(joe, "jane-device-1"));
        // cleaning
        assertEquals("My  Phone".replace("  ", " "), UserDevices.cleanName("  My \t Phone "));
        assertNull(UserDevices.cleanName("   "));
        assertNull(UserDevices.cleanName(null));
        assertEquals("invalid_name", assertThrows(HttpError.class, () -> UserDevices.cleanName("x".repeat(41))).code());
        assertEquals("invalid_name", assertThrows(HttpError.class, () -> UserDevices.cleanName("a\u0000b")).code());
        assertEquals("x".repeat(40), UserDevices.cleanClientName("x".repeat(50)));
        assertEquals("ab", UserDevices.cleanClientName("a\u0000b"));
        assertNull(UserDevices.cleanClientName(" \u0001 "));
    }

    private long count(String sql) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }
}
