package io.siggi.togethertunes.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.db.MigrationRunner.MigrationException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Behaviour of {@link MigrationRunner} that must hold for both dialects. */
abstract class MigrationContract {
    protected Database db;

    /** Opens a fresh, empty database. */
    protected abstract Database open() throws SQLException;

    @BeforeEach
    void setUp() throws SQLException {
        db = open();
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    protected static final Migration CREATE_A = Migration.of("0001_create_a.sql", """
            -- the first table; a ; in a comment
            CREATE TABLE a (
                id TEXT PRIMARY KEY,
                note TEXT NOT NULL DEFAULT 'x;y' /* ; in a block comment */
            );
            INSERT INTO a (id) VALUES ('first');
            """);
    protected static final Migration CREATE_B = Migration.of("0002_create_b.sql", """
            CREATE TABLE b (id TEXT PRIMARY KEY, a_id TEXT NOT NULL REFERENCES a (id));
            CREATE INDEX b_a_id ON b (a_id);
            """);
    protected static final Migration ADD_COLUMN = Migration.of("0003_add_column.sql",
            "ALTER TABLE a ADD COLUMN created_at BIGINT");

    protected MigrationRunner runner(Migration... migrations) {
        return new MigrationRunner(db, List.of(migrations));
    }

    protected boolean tableExists(String table) throws SQLException {
        return db.read(c -> {
            try (ResultSet rs = c.getMetaData().getTables(null, null, table, new String[] {"TABLE"})) {
                return rs.next();
            }
        });
    }

    protected long count(String table) throws SQLException {
        return db.read(c -> {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    @Test
    void appliesPendingMigrationsInOrderAndRecordsThem() throws SQLException {
        long before = EpochMs.now();
        // Given out of order: the runner sorts by version.
        MigrationRunner runner = runner(CREATE_B, ADD_COLUMN, CREATE_A);
        assertEquals(List.of(CREATE_A, CREATE_B, ADD_COLUMN), runner.migrate());

        assertTrue(tableExists("a"));
        assertTrue(tableExists("b"));
        assertEquals(1, count("a"));
        String note = db.read(c -> {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT note, created_at FROM a")) {
                rs.next();
                return rs.getString(1);
            }
        });
        assertEquals("x;y", note);

        Map<Integer, MigrationRunner.Applied> applied = runner.applied();
        assertEquals(List.of(1, 2, 3), new ArrayList<>(applied.keySet()));
        MigrationRunner.Applied first = applied.get(1);
        assertEquals("create_a", first.name());
        assertEquals(CREATE_A.checksum(), first.checksum());
        assertTrue(first.appliedAt() >= before && first.appliedAt() <= EpochMs.now());
    }

    @Test
    void secondRunAppliesNothing() throws SQLException {
        runner(CREATE_A, CREATE_B).migrate();
        assertEquals(List.of(), runner(CREATE_A, CREATE_B).migrate());
        assertEquals(1, count("a"));
    }

    @Test
    void appliesOnlyNewMigrationsLater() throws SQLException {
        runner(CREATE_A).migrate();
        assertEquals(List.of(CREATE_B, ADD_COLUMN), runner(CREATE_A, CREATE_B, ADD_COLUMN).migrate());
        assertEquals(3, count(MigrationRunner.TABLE));
    }

    @Test
    void noMigrationsJustCreatesTheTable() throws SQLException {
        assertEquals(List.of(), runner().migrate());
        assertTrue(tableExists(MigrationRunner.TABLE));
        assertEquals(0, count(MigrationRunner.TABLE));
    }

    @Test
    void failingMigrationIsRolledBackCompletely() throws SQLException {
        Migration broken = Migration.of("0002_broken.sql", """
                CREATE TABLE c (id TEXT PRIMARY KEY);
                INSERT INTO c (id) VALUES ('one');
                INSERT INTO a (id) VALUES ('second');
                INSERT INTO no_such_table (id) VALUES ('boom');
                """);
        SQLException e = assertThrows(SQLException.class, () -> runner(CREATE_A, broken, ADD_COLUMN).migrate());
        assertTrue(e.getMessage().contains("0002_broken.sql"), e.getMessage());
        assertTrue(e.getMessage().contains("no_such_table"), e.getMessage());

        // 0001 stays applied; nothing of 0002 (DDL included) remains; 0003 never ran.
        assertTrue(tableExists("a"));
        assertFalse(tableExists("c"));
        assertEquals(1, count("a"));
        assertEquals(List.of(1), new ArrayList<>(runner(CREATE_A).applied().keySet()));

        // Fixed file: the next start applies it and continues.
        Migration fixed = Migration.of("0002_broken.sql", "CREATE TABLE c (id TEXT PRIMARY KEY)");
        assertEquals(List.of(fixed, ADD_COLUMN), runner(CREATE_A, fixed, ADD_COLUMN).migrate());
        assertTrue(tableExists("c"));
    }

    @Test
    void editedMigrationStopsStartup() throws SQLException {
        runner(CREATE_A, CREATE_B).migrate();
        Migration edited = Migration.of("0002_create_b.sql", "CREATE TABLE b (id TEXT PRIMARY KEY)");
        MigrationException e = assertThrows(MigrationException.class, () -> runner(CREATE_A, edited, ADD_COLUMN).migrate());
        assertTrue(e.getMessage().contains("checksum"), e.getMessage());
        assertEquals(2, count(MigrationRunner.TABLE)); // 0003 not applied
    }

    @Test
    void lineEndingsDontChangeTheChecksum() throws SQLException {
        runner(CREATE_A).migrate();
        Migration crlf = Migration.of("0001_create_a.sql", CREATE_A.sql().replace("\n", "\r\n"));
        assertEquals(List.of(), runner(crlf).migrate());
    }

    @Test
    void missingFileForAppliedMigrationStopsStartup() throws SQLException {
        runner(CREATE_A, CREATE_B).migrate();
        MigrationException e = assertThrows(MigrationException.class, () -> runner(CREATE_A).migrate());
        assertTrue(e.getMessage().contains("0002_create_b.sql"), e.getMessage());
    }

    @Test
    void newMigrationBelowAnAppliedOneIsRefused() throws SQLException {
        runner(CREATE_A, ADD_COLUMN).migrate();
        MigrationException e = assertThrows(MigrationException.class,
                () -> runner(CREATE_A, CREATE_B, ADD_COLUMN).migrate());
        assertTrue(e.getMessage().contains("0002_create_b.sql"), e.getMessage());
        assertFalse(tableExists("b"));
    }

    @Test
    void duplicateVersionsAreRefused() {
        Migration other = Migration.of("0001_other.sql", "CREATE TABLE other (id TEXT)");
        assertThrows(MigrationException.class, () -> runner(CREATE_A, other));
    }

    @Test
    void transactionControlIsRefused() throws SQLException {
        Migration tx = Migration.of("0001_tx.sql", "CREATE TABLE t (id TEXT);\nCOMMIT;\nCREATE TABLE u (id TEXT);");
        MigrationException e = assertThrows(MigrationException.class, () -> runner(tx).migrate());
        assertTrue(e.getMessage().contains("COMMIT"), e.getMessage());
        assertFalse(tableExists("t"));
        assertEquals(0, count(MigrationRunner.TABLE));
    }

    @Test
    void applicationMigrationsApplyToAnEmptyDatabase() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        assertEquals(files, MigrationRunner.migrate(db));
        assertEquals(List.of(), MigrationRunner.migrate(db));
        assertEquals(files.size(), count(MigrationRunner.TABLE));
    }

    /**
     * 0017 moves the RTMP idle stop's stored values to the auto turn-off's names: the room setting
     * {@code outputs.rtmp.idleStopMinutes} → {@code outputs.autoOffMinutes} (other settings kept,
     * an emptied {@code outputs.rtmp} dropped, invalid JSON left alone) and the server setting
     * {@code outputs.rtmp.maxIdleStopMinutes} → {@code outputs.maxAutoOffMinutes}.
     */
    @Test
    void autoOffMigrationMovesTheIdleStopSettings() throws SQLException {
        Migration autoOff = MigrationRunner.loadClasspath(getClass().getClassLoader(), MigrationRunner.CLASSPATH_ROOT,
                db.dialect()).stream().filter(m -> m.name().contains("output_auto_off")).findFirst().orElseThrow();
        Migration tables = Migration.of("0001_tables.sql", """
                CREATE TABLE rooms (id TEXT PRIMARY KEY, settings_json TEXT NOT NULL);
                CREATE TABLE settings (key TEXT NOT NULL PRIMARY KEY, value_json TEXT NOT NULL);
                INSERT INTO rooms (id, settings_json) VALUES
                    ('only', '{"outputs":{"rtmp":{"idleStopMinutes":25}}}'),
                    ('mixed', '{"gapMs":5,"outputs":{"rtmp":{"idleStopMinutes":3,"playbackUrl":"https://x.example/v"},"ts":{"join":"latest"}}}'),
                    ('none', '{"gapMs":5}'),
                    ('broken', 'not json'),
                    ('array', '[1]');
                INSERT INTO settings (key, value_json) VALUES ('outputs.rtmp.maxIdleStopMinutes', '30'),
                    ('outputs.ts.enabled', 'false');
                """);
        Migration moved = new Migration(2, autoOff.name(), autoOff.sql(), autoOff.checksum());
        runner(tables, moved).migrate();
        Map<String, String> rooms = new java.util.HashMap<>();
        Map<String, String> settings = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT id, settings_json FROM rooms")) {
                    while (rs.next()) {
                        rooms.put(rs.getString(1), rs.getString(2));
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT key, value_json FROM settings")) {
                    while (rs.next()) {
                        settings.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
            return null;
        });
        assertEquals(com.google.gson.JsonParser.parseString("{\"outputs\":{\"autoOffMinutes\":25}}"),
                com.google.gson.JsonParser.parseString(rooms.get("only")));
        assertEquals(com.google.gson.JsonParser.parseString("{\"gapMs\":5,\"outputs\":{\"rtmp\":{\"playbackUrl\":"
                        + "\"https://x.example/v\"},\"ts\":{\"join\":\"latest\"},\"autoOffMinutes\":3}}"),
                com.google.gson.JsonParser.parseString(rooms.get("mixed")));
        assertEquals(com.google.gson.JsonParser.parseString("{\"gapMs\":5}"),
                com.google.gson.JsonParser.parseString(rooms.get("none")));
        assertEquals("not json", rooms.get("broken"));
        assertEquals("[1]", rooms.get("array"));
        assertEquals(Map.of("outputs.maxAutoOffMinutes", "30", "outputs.ts.enabled", "false"), settings);
    }

    /**
     * 0025 turns the room setting {@code overlay.enabled} into {@code overlay.mode}: true →
     * {@code "always"}, false → nothing (the default {@code off}); other settings kept, an emptied
     * {@code overlay} group dropped, invalid JSON left alone.
     */
    @Test
    void overlayModeMigrationMovesTheRoomSwitch() throws SQLException {
        Migration mode = MigrationRunner.loadClasspath(getClass().getClassLoader(), MigrationRunner.CLASSPATH_ROOT,
                db.dialect()).stream().filter(m -> m.name().contains("overlay_mode")).findFirst().orElseThrow();
        Migration tables = Migration.of("0001_tables.sql", """
                CREATE TABLE rooms (id TEXT PRIMARY KEY, settings_json TEXT NOT NULL);
                INSERT INTO rooms (id, settings_json) VALUES
                    ('on', '{"overlay":{"enabled":true}}'),
                    ('onMixed', '{"gapMs":5,"overlay":{"enabled":true,"corner":"tl","heightPct":30}}'),
                    ('off', '{"overlay":{"enabled":false}}'),
                    ('offMixed', '{"overlay":{"enabled":false,"margin":4},"audioOnly":true}'),
                    ('none', '{"gapMs":5}'),
                    ('odd', '{"overlay":7}'),
                    ('broken', 'not json'),
                    ('array', '[1]');
                """);
        runner(tables, new Migration(2, mode.name(), mode.sql(), mode.checksum())).migrate();
        Map<String, String> rooms = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT id, settings_json FROM rooms")) {
                while (rs.next()) {
                    rooms.put(rs.getString(1), rs.getString(2));
                }
            }
            return null;
        });
        java.util.function.Function<String, com.google.gson.JsonElement> json = com.google.gson.JsonParser::parseString;
        assertEquals(json.apply("{\"overlay\":{\"mode\":\"always\"}}"), json.apply(rooms.get("on")));
        assertEquals(json.apply("{\"gapMs\":5,\"overlay\":{\"corner\":\"tl\",\"heightPct\":30,\"mode\":\"always\"}}"),
                json.apply(rooms.get("onMixed")));
        assertEquals(json.apply("{}"), json.apply(rooms.get("off")));
        assertEquals(json.apply("{\"overlay\":{\"margin\":4},\"audioOnly\":true}"), json.apply(rooms.get("offMixed")));
        assertEquals(json.apply("{\"gapMs\":5}"), json.apply(rooms.get("none")));
        assertEquals(json.apply("{\"overlay\":7}"), json.apply(rooms.get("odd")));
        assertEquals("not json", rooms.get("broken"));
        assertEquals("[1]", rooms.get("array"));
        // As the settings read them.
        assertEquals(io.siggi.togethertunes.rooms.RoomSettings.OverlayMode.ALWAYS,
                io.siggi.togethertunes.rooms.RoomSettings.parse(rooms.get("onMixed")).overlayMode());
        assertEquals(io.siggi.togethertunes.rooms.RoomSettings.OverlayMode.OFF,
                io.siggi.togethertunes.rooms.RoomSettings.parse(rooms.get("offMixed")).overlayMode());
    }

    /**
     * 0023 adds the media types (docs/media-types.md): audio items and video items presented as
     * audio become {@code audio}, other videos {@code uncategorized}; {@code present_as_audio} is
     * gone; media version rows take the type (an audio version {@code audio}).
     */
    @Test
    void mediaTypeMigrationFoldsPresentAsAudio() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration mediaTypes = files.stream().filter(m -> m.name().contains("media_types")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < mediaTypes.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u', 'U', 1)");
        String insert = "INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at, present_as_audio) VALUES ";
        exec(insert + "('a', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 0)");
        exec(insert + "('v', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 0)");
        exec(insert + "('p', 'video', 't', 'youtube', 'u1', 1, 'ready', '720p30', 1, 1)");
        String version = "INSERT INTO media_versions (item_id, version, published_at, kind, output_profile) VALUES ";
        exec(version + "('v', 1, 1, 'video', '720p30')");
        exec(version + "('v', 2, 1, 'audio', '720p30')");
        exec(version + "('p', 1, 1, 'video', '720p30')");
        new MigrationRunner(db, files).migrate();
        Map<String, String> types = new java.util.HashMap<>();
        Map<String, String> versions = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT id, media_type, show_name, season_number, episode_number,"
                        + " last_viewed_at, pinned_at, pinned_by_user_id FROM items")) {
                    while (rs.next()) {
                        types.put(rs.getString(1), rs.getString(2));
                        for (int i = 3; i <= 8; i++) {
                            rs.getObject(i);
                            assertTrue(rs.wasNull(), rs.getString(1) + " column " + i);
                        }
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT item_id, version, media_type FROM media_versions")) {
                    while (rs.next()) {
                        versions.put(rs.getString(1) + rs.getInt(2), rs.getString(3));
                    }
                }
            }
            return null;
        });
        assertEquals(Map.of("a", "audio", "v", "uncategorized", "p", "audio"), types);
        assertEquals(Map.of("v1", "uncategorized", "v2", "audio", "p1", "audio"), versions);
        assertThrows(SQLException.class, () -> exec("SELECT present_as_audio FROM items"));
        assertThrows(SQLException.class, () -> exec("UPDATE items SET media_type = 'song' WHERE id = 'v'"));
        assertThrows(SQLException.class, () -> exec("UPDATE items SET episode_number = -1 WHERE id = 'v'"));
        // new rows default to uncategorized
        exec(insert.replace(", present_as_audio)", ")")
                + "('n', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        assertEquals("uncategorized", db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT media_type FROM items WHERE id = 'n'")) {
                rs.next();
                return rs.getString(1);
            }
        }));
    }

    /**
     * 0039 adds the media type {@code video}: existing items keep their types, {@code video} is
     * accepted, unknown types still aren't, new rows still default to {@code uncategorized}.
     */
    @Test
    void videoMediaTypeMigrationKeepsTypes() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration video = files.stream().filter(m -> m.name().contains("video_media_type")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < video.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u', 'U', 1)");
        String insert = "INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at, media_type, show_name, episode_number) VALUES ";
        exec(insert + "('a', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 'audio', NULL, NULL)");
        exec(insert + "('m', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 'music_video', NULL, NULL)");
        exec(insert + "('s', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 'show', 'S', 2)");
        exec(insert + "('u', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1, 'uncategorized', NULL, NULL)");
        assertThrows(SQLException.class, () -> exec("UPDATE items SET media_type = 'video' WHERE id = 'u'"));
        new MigrationRunner(db, files).migrate();
        exec("UPDATE items SET media_type = 'video' WHERE id = 'u'");
        assertThrows(SQLException.class, () -> exec("UPDATE items SET media_type = 'clip' WHERE id = 'u'"));
        exec("INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at) VALUES ('n', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        Map<String, String> types = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, media_type, show_name FROM items")) {
                while (rs.next()) {
                    types.put(rs.getString(1), rs.getString(2) + (rs.getString(3) == null ? "" : ":" + rs.getString(3)));
                }
            }
            return null;
        });
        assertEquals(Map.of("a", "audio", "m", "music_video", "s", "show:S", "u", "video", "n", "uncategorized"), types);
    }

    /**
     * 0040 records whether an item's cover was checked for letterbox bars: existing items start
     * unchecked (the one-time pass checks them), new rows checked (their covers are trimmed when made).
     */
    @Test
    void coverBarsCheckedExistingZeroNewOne() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration bars = files.stream().filter(m -> m.name().contains("cover_bars_checked")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < bars.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u', 'U', 1)");
        String insert = "INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at) VALUES ";
        exec(insert + "('old', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        new MigrationRunner(db, files).migrate();
        exec(insert + "('new', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        Map<String, Integer> checked = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, cover_bars_checked FROM items")) {
                while (rs.next()) {
                    checked.put(rs.getString(1), rs.getInt(2));
                }
            }
            return null;
        });
        assertEquals(Map.of("old", 0, "new", 1), checked);
        assertThrows(SQLException.class, () -> exec("UPDATE items SET cover_bars_checked = 2 WHERE id = 'new'"));
    }

    /**
     * 0041 adds library imports (docs/library-and-ingest.md#library-import): the import and its tracks
     * (states checked), going with the user, and the persistent ID an imported playlist remembers.
     */
    @Test
    void libraryImports() throws SQLException {
        new MigrationRunner(db, MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect())).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u', 'U', 1)");
        exec("INSERT INTO library_imports (id, user_id, started_by_user_id, source_json, smart_playlists, state,"
                + " counts_json, problems_json, playlists_json, created_at, updated_at)"
                + " VALUES ('i1', 'u1', 'u1', '{}', 0, 'checking', '{}', '[]', '[]', 1, 1)");
        assertThrows(SQLException.class, () -> exec("UPDATE library_imports SET state = 'bogus' WHERE id = 'i1'"));
        exec("INSERT INTO library_import_tracks (import_id, position, track_id, path, size, details_json, state)"
                + " VALUES ('i1', 0, '101', 'Media.localized/a.m4a', 3, '{}', 'pending')");
        assertThrows(SQLException.class, () -> exec("UPDATE library_import_tracks SET state = 'bogus'"));
        exec("INSERT INTO playlists (id, owner_id, name, created_at, updated_at, import_persistent_id)"
                + " VALUES ('p1', 'u1', 'Mix', 1, 1, 'ABC')");
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT import_persistent_id FROM playlists WHERE id = 'p1'")) {
                assertTrue(rs.next());
                assertEquals("ABC", rs.getString(1));
            }
            return null;
        });
    }

    /**
     * 0024 records whether an item's files (and each media version's) were encoded with the loudness
     * normalisation (docs/media-types.md#loudness): every existing encode was.
     */
    @Test
    void loudnessNormalizedDefaultsToOne() throws SQLException {
        new MigrationRunner(db, MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect())).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u', 'U', 1)");
        exec("INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at) VALUES ('v', 'video', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        exec("INSERT INTO media_versions (item_id, version, published_at, kind, output_profile)"
                + " VALUES ('v', 1, 1, 'video', '720p30')");
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                for (String sql : List.of("SELECT loudness_normalized FROM items",
                        "SELECT loudness_normalized FROM media_versions")) {
                    try (ResultSet rs = st.executeQuery(sql)) {
                        assertTrue(rs.next());
                        assertEquals(1, rs.getInt(1), sql);
                    }
                }
            }
            return null;
        });
    }

    /**
     * 0027 removes item sharing and {@code guests.download} (docs/ui.md#existing-features-in-the-new-ui):
     * entries a share made become ordinary ({@code via='manual'}) library entries, the other entries
     * are untouched, {@code shared_by_user_id} and {@code shares} are gone, the stored setting is
     * deleted (other settings kept).
     */
    @Test
    void removeSharingKeepsSharedEntriesAsOrdinaryOnes() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration removal = files.stream().filter(m -> m.name().contains("remove_sharing")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < removal.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1), ('u2', 'u2', 'U2', 1)");
        exec("INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at) VALUES ('i1', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1),"
                + " ('i2', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1)");
        exec("INSERT INTO library_entries (user_id, item_id, added_at, via, shared_by_user_id) VALUES"
                + " ('u1', 'i1', 5, 'upload', NULL), ('u2', 'i1', 7, 'share', 'u1'), ('u2', 'i2', 9, 'youtube', NULL)");
        exec("INSERT INTO shares (id, item_id, from_user_id, to_user_id, message, created_at, seen)"
                + " VALUES ('s1', 'i1', 'u1', 'u2', 'hi', 7, 0)");
        exec("INSERT INTO settings (key, value_json) VALUES ('guests.download', 'true'), ('guests.canVote', 'false')");
        new MigrationRunner(db, files).migrate();
        Map<String, String> entries = new java.util.HashMap<>();
        Map<String, String> settings = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT user_id, item_id, added_at, via FROM library_entries")) {
                    while (rs.next()) {
                        entries.put(rs.getString(1) + "/" + rs.getString(2), rs.getLong(3) + " " + rs.getString(4));
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT key, value_json FROM settings")) {
                    while (rs.next()) {
                        settings.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
            return null;
        });
        assertEquals(Map.of("u1/i1", "5 upload", "u2/i1", "7 manual", "u2/i2", "9 youtube"), entries);
        assertEquals(Map.of("guests.canVote", "false"), settings);
        assertFalse(tableExists("shares"));
        assertThrows(SQLException.class, () -> exec("SELECT shared_by_user_id FROM library_entries"));
    }

    /**
     * 0045 adds the app login's codes ({@code oauth_codes}, gone with their user) and labels sessions:
     * existing sessions are no app logins ({@code label} and {@code app_client_id} {@code NULL}).
     */
    @Test
    void appLoginCodesAndSessionLabels() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration app = files.stream().filter(m -> m.name().contains("app_login")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < app.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1)");
        exec("INSERT INTO sessions (id, user_id, token_hash, kind, created_at, last_seen_at, expires_at)"
                + " VALUES ('s1', 'u1', 'h1', 'cookie', 1, 1, 1800000000000)");
        new MigrationRunner(db, files).migrate();
        exec("INSERT INTO sessions (id, user_id, token_hash, kind, created_at, last_seen_at, expires_at, label,"
                + " app_client_id) VALUES ('s2', 'u1', 'h2', 'bearer', 1, 1, 1800000000000, 'Phone', 'togethertunes-app')");
        exec("INSERT INTO oauth_codes (id, code_hash, user_id, client_id, redirect_uri, code_challenge, device_name,"
                + " created_at, expires_at) VALUES ('c1', 'ch', 'u1', 'togethertunes-app', 'togethertunes://auth/callback',"
                + " 'x', 'Phone', 1800000000000, 1800000060000)");
        assertThrows(SQLException.class, () -> exec("INSERT INTO oauth_codes (id, code_hash, user_id, client_id,"
                + " redirect_uri, code_challenge, device_name, created_at, expires_at) VALUES ('c2', 'ch', 'u1', 'a', 'b',"
                + " 'x', 'Phone', 1, 2)"), "code hashes are unique");
        Map<String, String> labels = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, label, app_client_id FROM sessions")) {
                while (rs.next()) {
                    labels.put(rs.getString(1), rs.getString(2) + "/" + rs.getString(3));
                }
            }
            return null;
        });
        assertEquals(Map.of("s1", "null/null", "s2", "Phone/togethertunes-app"), labels);
        exec("DELETE FROM users WHERE id = 'u1'");
        assertEquals(0, count("oauth_codes"));
    }

    /**
     * 0046 adds the app login's device codes ({@code oauth_device_codes}): pending ones have no user,
     * device code hashes and user codes are unique, and a decided one goes with its user.
     */
    @Test
    void appLoginDeviceCodes() throws SQLException {
        new MigrationRunner(db, MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect())).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1)");
        exec("INSERT INTO oauth_device_codes (id, device_code_hash, user_code, client_id, device_name, created_at,"
                + " expires_at, interval_s) VALUES ('d1', 'h1', 'BCDFGHJK', 'togethertunes-app', 'TV', 1, 600001, 5)");
        exec("INSERT INTO oauth_device_codes (id, device_code_hash, user_code, client_id, device_name, created_at,"
                + " expires_at, interval_s, user_id, decision, decided_at) VALUES ('d2', 'h2', 'LMNPQRST',"
                + " 'togethertunes-app', 'TV', 1, 600001, 5, 'u1', 'allow', 2)");
        assertThrows(SQLException.class, () -> exec("INSERT INTO oauth_device_codes (id, device_code_hash, user_code,"
                + " client_id, device_name, created_at, expires_at, interval_s) VALUES ('d3', 'h1', 'VWXZBCDF', 'a', 'TV',"
                + " 1, 2, 5)"), "device code hashes are unique");
        assertThrows(SQLException.class, () -> exec("INSERT INTO oauth_device_codes (id, device_code_hash, user_code,"
                + " client_id, device_name, created_at, expires_at, interval_s) VALUES ('d4', 'h4', 'BCDFGHJK', 'a', 'TV',"
                + " 1, 2, 5)"), "user codes are unique");
        exec("DELETE FROM users WHERE id = 'u1'");
        assertEquals(1, count("oauth_device_codes"));
    }

    /** 0044 gives users a {@code deleted_at} (epoch ms): existing users are live ({@code NULL}). */
    @Test
    void userDeletedAtStartsEmpty() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration deleted = files.stream().filter(m -> m.name().contains("user_deleted")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < deleted.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1)");
        new MigrationRunner(db, files).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at, deleted_at) VALUES ('u2', 'u2', 'U2', 1, 1800000000000)");
        Map<String, Long> at = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, deleted_at FROM users")) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    long v = rs.getLong(2);
                    at.put(id, rs.wasNull() ? null : v);
                }
            }
            return null;
        });
        assertTrue(at.containsKey("u1"));
        assertNull(at.get("u1"));
        assertEquals(1800000000000L, at.get("u2"));
    }

    /**
     * 0043 gives users a profile picture version ({@code avatar_version}, epoch ms): existing users
     * have none ({@code NULL}), and a version as large as an epoch ms fits.
     */
    @Test
    void userAvatarVersionStartsEmpty() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration avatars = files.stream().filter(m -> m.name().contains("user_avatars")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < avatars.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1), ('u2', 'u2', 'U2', 1)");
        new MigrationRunner(db, files).migrate();
        exec("UPDATE users SET avatar_version = 1800000000000 WHERE id = 'u2'");
        Map<String, Long> versions = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, avatar_version FROM users")) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    long v = rs.getLong(2);
                    versions.put(id, rs.wasNull() ? null : v);
                }
            }
            return null;
        });
        assertTrue(versions.containsKey("u1"));
        assertNull(versions.get("u1"));
        assertEquals(1800000000000L, versions.get("u2"));
    }

    /**
     * 0042 deletes the stored yt-dlp cookies file and PO token provider settings (YouTube goes
     * through the YouTube service, docs/library-and-ingest.md#youtube-caching); the other settings,
     * the {@code ytdlp.enabled} switch among them, are kept.
     */
    @Test
    void removeYtdlpSettingsKeepsTheOthers() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration removal = files.stream().filter(m -> m.name().contains("remove_ytdlp_settings")).findFirst()
                .orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < removal.version()).toList()).migrate();
        exec("INSERT INTO settings (key, value_json) VALUES ('ytdlp.cookiesFile', '\"/srv/cookies.txt\"'),"
                + " ('ytdlp.poTokenProviderUrl', '\"http://pot:4416\"'), ('ytdlp.enabled', 'false'),"
                + " ('youtube.serviceUrl', '\"http://ytsucks:8080\"')");
        new MigrationRunner(db, files).migrate();
        Map<String, String> settings = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT key, value_json FROM settings")) {
                while (rs.next()) {
                    settings.put(rs.getString(1), rs.getString(2));
                }
            }
            return null;
        });
        assertEquals(Map.of("ytdlp.enabled", "false", "youtube.serviceUrl", "\"http://ytsucks:8080\""), settings);
    }

    /**
     * Migration {@code 0028_playlists_v2}: playlists keep the order they were listed in (most
     * recently changed first, per owner) as positions 1..n, none is built in, and every item in a
     * playlist ends up in its owner's library (added when it first went into one of their
     * playlists; existing entries untouched, other users' libraries untouched).
     */
    @Test
    void playlistsV2KeepsTheOrderAndFillsTheLibraries() throws SQLException {
        List<Migration> files = MigrationRunner.loadClasspath(getClass().getClassLoader(),
                MigrationRunner.CLASSPATH_ROOT, db.dialect());
        Migration v2 = files.stream().filter(m -> m.name().contains("playlists_v2")).findFirst().orElseThrow();
        new MigrationRunner(db, files.stream().filter(m -> m.version() < v2.version()).toList()).migrate();
        exec("INSERT INTO users (id, username, display_name, created_at) VALUES ('u1', 'u1', 'U1', 1), ('u2', 'u2', 'U2', 1)");
        exec("INSERT INTO items (id, kind, title, source, added_by_user_id, added_at, status, output_profile,"
                + " last_referenced_at) VALUES ('i1', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1),"
                + " ('i2', 'audio', 't', 'upload', 'u1', 1, 'ready', '720p30', 1),"
                + " ('i3', 'video', 't', 'upload', 'u1', 1, 'purged', '720p30', 1)");
        exec("INSERT INTO playlists (id, owner_id, name, created_at, updated_at) VALUES"
                + " ('p1', 'u1', 'a', 1, 10), ('p2', 'u1', 'b', 1, 30), ('p3', 'u1', 'c', 1, 10), ('p4', 'u2', 'd', 1, 5)");
        exec("INSERT INTO playlist_entries (id, playlist_id, item_id, position, added_at) VALUES"
                + " ('e1', 'p1', 'i1', 1, 50), ('e2', 'p2', 'i1', 1, 40), ('e3', 'p1', 'i2', 2, 60),"
                + " ('e4', 'p3', 'i3', 1, 70), ('e5', 'p4', 'i1', 1, 80)");
        exec("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES ('u1', 'i2', 5, 'upload')");
        new MigrationRunner(db, files).migrate();
        Map<String, String> playlists = new java.util.HashMap<>();
        Map<String, String> entries = new java.util.HashMap<>();
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT id, position, builtin FROM playlists")) {
                    while (rs.next()) {
                        playlists.put(rs.getString(1), rs.getLong(2) + " " + rs.getString(3));
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT user_id, item_id, added_at, via FROM library_entries")) {
                    while (rs.next()) {
                        entries.put(rs.getString(1) + "/" + rs.getString(2), rs.getLong(3) + " " + rs.getString(4));
                    }
                }
            }
            return null;
        });
        // u1: p2 (updated 30) first, then p3 and p1 (both 10: the larger id first)
        assertEquals(Map.of("p2", "1 null", "p3", "2 null", "p1", "3 null", "p4", "1 null"), playlists);
        assertEquals(Map.of("u1/i1", "40 manual", "u1/i2", "5 upload", "u1/i3", "70 manual", "u2/i1", "80 manual"),
                entries);
        // at most one Liked Songs per user
        exec("INSERT INTO playlists (id, owner_id, name, created_at, updated_at, builtin) VALUES"
                + " ('l1', 'u1', 'Liked Songs', 1, 1, 'likes'), ('l2', 'u2', 'Liked Songs', 1, 1, 'likes')");
        assertThrows(SQLException.class, () -> exec("INSERT INTO playlists (id, owner_id, name, created_at,"
                + " updated_at, builtin) VALUES ('l3', 'u1', 'Liked Songs', 1, 1, 'likes')"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO playlists (id, owner_id, name, created_at,"
                + " updated_at, builtin) VALUES ('l4', 'u1', 'x', 1, 1, 'other')"));
    }

    /** Runs {@code sql} on the write connection. */
    protected void exec(String sql) throws SQLException {
        db.write((Connection c) -> {
            try (Statement st = c.createStatement()) {
                st.execute(sql);
            }
            return null;
        });
    }
}
