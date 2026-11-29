package io.siggi.togethertunes.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.config.OutputEncoding;
import io.siggi.togethertunes.config.OutputProfile;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.PostgresDialect;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.ingest.IngestJobs;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The offline sync on PostgreSQL never misses a change whose transaction commits after a sync
 * already saw a later one ({@link SyncSql}): T1 changes something and stays open, T2 changes
 * something else and commits, a sync runs and returns its version, T1 commits, and the next sync
 * from that version reports T1's change. For a library entry, a removal, an item change seen
 * through the library, and a playlist's version.
 */
class PostgresLateCommitSyncIT {
    private static PostgreSQLContainer postgres;
    private static final Library.YoutubeCheck NO_CHECK = () -> {
        throw new AssertionError("no YouTube check expected");
    };

    private Database db;
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private Library library;
    private Playlists playlists;
    private LibrarySync sync;
    private Actor.User alice;
    private final List<Connection> open = new ArrayList<>();

    @BeforeAll
    static void startPostgres() {
        postgres = new PostgreSQLContainer("postgres:16-alpine");
        postgres.start();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static Properties credentials() {
        Properties p = new Properties();
        p.setProperty("user", postgres.getUsername());
        p.setProperty("password", postgres.getPassword());
        return p;
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection admin = DriverManager.getConnection(postgres.getJdbcUrl(), credentials());
             Statement st = admin.createStatement()) {
            st.execute("DROP SCHEMA public CASCADE");
            st.execute("CREATE SCHEMA public");
        }
        db = Database.open(postgres.getJdbcUrl(), credentials(),
                Database.PoolSettings.defaults(PostgresDialect.INSTANCE));
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        IngestJobs jobs = new IngestJobs(db, clock);
        YoutubeImports youtube = new YoutubeImports(db, io.siggi.togethertunes.youtube.YoutubeService.none(),
                jobs, () -> {
                }, OutputEncoding.defaultFor(OutputProfile.P720_30), 600, clock);
        playlists = new Playlists(db, youtube, clock);
        library = playlists.library();
        sync = library.sync();
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        alice = new Actor.User(accounts.createLocal("alice", "alice", "alice-password", false, null,
                "account.register").id(), "s1", Actor.Via.BEARER);
    }

    @AfterEach
    void tearDown() throws SQLException {
        for (Connection c : open) {
            c.rollback();
            c.close();
        }
        if (db != null) {
            db.close();
        }
    }

    /** A connection of its own with an open transaction: a writer that hasn't committed yet. */
    private Connection transaction() throws SQLException {
        Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), credentials());
        c.setAutoCommit(false);
        open.add(c);
        return c;
    }

    private static void sql(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private String song(String title) throws SQLException {
        String id = UuidV7.newId();
        db.write(c -> {
            sql(c, "INSERT INTO items (id, kind, title, artist, duration_ms, source, added_by_user_id, added_at,"
                    + " status, output_profile, last_referenced_at, media_type)"
                    + " VALUES (?, 'audio', ?, 'Artist', 1000, 'upload', ?, 1, 'ready', '720p30', 1, 'audio')",
                    id, title, alice.userId());
            return null;
        });
        return id;
    }

    private String inLibrary(String title) throws Exception {
        String id = song(title);
        library.add(alice, id, NO_CHECK);
        return id;
    }

    /** One whole sync (every page) since {@code since}. */
    private record Synced(long version, List<String> upserted, List<String> removed) {
    }

    private Synced sync(long since) throws SQLException {
        List<String> upserted = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        String cursor = null;
        long version = -1;
        do {
            LibrarySync.Changes page = sync.changes(alice.userId(), since, cursor, 1);
            assertFalse(page.full());
            if (version < 0) {
                version = page.libraryVersion();
                removed.addAll(page.removed());
            }
            page.upserted().forEach(e -> upserted.add(e.item().id()));
            cursor = page.nextCursor();
        } while (cursor != null);
        return new Synced(version, upserted, removed);
    }

    /** T2: changes {@code other}'s entry on a connection of its own and commits. */
    private void otherWriterCommits(String other) throws SQLException {
        Connection t2 = transaction();
        sql(t2, "UPDATE library_entries SET added_at = 7 WHERE user_id = ? AND item_id = ?", alice.userId(), other);
        t2.commit();
    }

    private static long scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); java.sql.ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void aLibraryEntryChangedByATransactionThatCommitsLateIsReported() throws Exception {
        String mine = inLibrary("Late");
        String other = inLibrary("Early");
        long v0 = sync.libraryVersion(alice.userId());

        Connection t1 = transaction();
        sql(t1, "UPDATE library_entries SET added_at = 42 WHERE user_id = ? AND item_id = ?", alice.userId(), mine);
        otherWriterCommits(other);
        // With 0047's sequence alone this change was lost: T1's version is below T2's.
        long t1Version = scalar(t1, "SELECT version FROM library_entries WHERE item_id = '" + mine + "'");
        long t2Version = db.read(c -> scalar(c, "SELECT version FROM library_entries WHERE item_id = '" + other + "'"));
        assertTrue(t1Version < t2Version, t1Version + " < " + t2Version);

        Synced during = sync(v0);
        assertEquals(List.of(other), during.upserted());
        assertEquals(during.version(), sync.libraryVersion(alice.userId()), "GET /api/me says the same");
        t1.commit();

        long after = sync.libraryVersion(alice.userId());
        assertNotEquals(during.version(), after, "the app sees there is something to sync");
        Synced next = sync(during.version());
        assertTrue(next.upserted().contains(mine), "T1's change is reported: " + next.upserted());
        assertEquals(42, library.get(alice.userId(), mine).addedAt());
        assertEquals(after, next.version());
        // Once nothing is in flight any more, a sync from there is empty.
        assertEquals(List.of(), sync(next.version()).upserted());
        assertTrue(next.version() > during.version(), "only grows");
    }

    @Test
    void aRemovalByATransactionThatCommitsLateIsReported() throws Exception {
        String mine = inLibrary("Removed late");
        String other = inLibrary("Early");
        long v0 = sync.libraryVersion(alice.userId());

        Connection t1 = transaction();
        sql(t1, "DELETE FROM library_entries WHERE user_id = ? AND item_id = ?", alice.userId(), mine);
        otherWriterCommits(other);

        Synced during = sync(v0);
        assertEquals(List.of(other), during.upserted());
        assertEquals(List.of(), during.removed());
        t1.commit();

        Synced next = sync(during.version());
        assertEquals(List.of(mine), next.removed());
        assertTrue(next.version() > during.version());
        assertEquals(List.of(), sync(next.version()).removed());
    }

    @Test
    void anItemChangeByATransactionThatCommitsLateIsReportedThroughTheLibraryAndPlaylist() throws Exception {
        String mine = inLibrary("Old title");
        String other = inLibrary("Early");
        String pl = playlists.create(alice.userId(), "Mix", null).id();
        playlists.add(alice, pl, mine, null, NO_CHECK);
        long v0 = sync.libraryVersion(alice.userId());

        Connection t1 = transaction();
        sql(t1, "UPDATE items SET title = 'New title' WHERE id = ?", mine);
        otherWriterCommits(other);
        // A playlist change committed after T1 took its item's version.
        Connection t3 = transaction();
        sql(t3, "UPDATE playlists SET name = 'Mix 2' WHERE id = ?", pl);
        t3.commit();

        Synced during = sync(v0);
        assertEquals(List.of(other), during.upserted());
        long playlistDuring = playlists.version(alice.userId(), pl);
        assertEquals("Old title", playlists.get(alice.userId(), pl).entries().get(0).item().title());
        t1.commit();

        Synced next = sync(during.version());
        assertTrue(next.upserted().contains(mine), "T1's item change is reported: " + next.upserted());
        assertEquals("New title", library.get(alice.userId(), mine).item().title());
        long playlistAfter = playlists.version(alice.userId(), pl);
        assertTrue(playlistAfter > playlistDuring, "the playlist's version (ETag) moves: " + playlistDuring
                + " -> " + playlistAfter);
        assertEquals("New title", playlists.get(alice.userId(), pl).entries().get(0).item().title());
    }

    @Test
    void whileATransactionRunsTheVersionStaysBelowIt() throws Exception {
        String mine = inLibrary("Late");
        String other = inLibrary("Early");
        Connection t1 = transaction();
        sql(t1, "UPDATE library_entries SET added_at = 42 WHERE user_id = ? AND item_id = ?", alice.userId(), mine);
        long t1Xid = scalar(t1, "SELECT CAST(CAST(pg_current_xact_id() AS TEXT) AS BIGINT)");
        otherWriterCommits(other);
        long v = sync.libraryVersion(alice.userId());
        assertTrue(v <= t1Xid, v + " <= " + t1Xid);
        // Syncs while T1 runs re-send what came after it (harmless upserts) and never pass it.
        Synced first = sync(v);
        assertEquals(List.of(other), first.upserted());
        Synced again = sync(first.version());
        assertEquals(List.of(other), again.upserted());
        assertTrue(again.version() <= t1Xid);
        t1.commit();
        Synced done = sync(again.version());
        assertTrue(done.upserted().contains(mine));
        assertTrue(done.version() > t1Xid);
    }
}
