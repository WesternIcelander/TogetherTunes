package io.siggi.togethertunes.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.DataDir;
import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.config.OutputEncoding;
import io.siggi.togethertunes.config.OutputProfile;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.ingest.IngestJobs;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The offline sync's versions ({@link LibrarySync}, {@link Playlists.Playlist#version}, migration
 * 0047's triggers): every write path that changes what a library or playlist shows moves the right
 * versions and only those (an unrelated user's and playlist's stay); {@code changes} (upserts,
 * removals, re-add after remove, paging, the {@code full} cases) and the tombstone sweep.
 */
abstract class LibrarySyncContract {
    @TempDir
    Path dir;

    protected Database db;
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private Library library;
    private Playlists playlists;
    private LibrarySync sync;
    private Items items;
    private Actor.User alice;
    private Actor.User bob;
    private Actor.User carol;
    private static final Library.YoutubeCheck NO_CHECK = () -> {
        throw new AssertionError("no YouTube check expected");
    };

    /** Opens a fresh, empty database. */
    protected abstract Database open() throws SQLException;

    @BeforeEach
    void setUp() throws Exception {
        db = open();
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        IngestJobs jobs = new IngestJobs(db, clock);
        YoutubeImports youtube = new YoutubeImports(db, io.siggi.togethertunes.youtube.YoutubeService.none(),
                jobs, () -> {
                }, OutputEncoding.defaultFor(OutputProfile.P720_30), 600, clock);
        playlists = new Playlists(db, youtube, clock);
        library = playlists.library();
        sync = library.sync();
        items = new Items(db, DataDir.create(dir.resolve("data")), clock);
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        alice = user(accounts, "alice", "s1");
        bob = user(accounts, "bob", "s2");
        carol = user(accounts, "carol", "s3");
    }

    private static Actor.User user(Accounts accounts, String name, String session) throws Exception {
        return new Actor.User(accounts.createLocal(name, name, name + "-password", false, null,
                "account.register").id(), session, Actor.Via.BEARER);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    // ------------------------------------------------------------------ fixture

    private String item(String kind, String mediaType, String title) throws SQLException {
        String id = UuidV7.newId();
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO items (id, kind, title, artist, duration_ms,"
                    + " source, added_by_user_id, added_at, status, output_profile, last_referenced_at, media_type,"
                    + " show_name, season_number, episode_number)"
                    + " VALUES (?, ?, ?, 'Artist', 1000, 'upload', ?, 1, 'ready', '720p30', 1, ?, ?, ?, ?)")) {
                ps.setString(1, id);
                ps.setString(2, kind);
                ps.setString(3, title);
                ps.setString(4, alice.userId());
                ps.setString(5, mediaType);
                boolean show = mediaType.equals("show");
                ps.setString(6, show ? "Show" : null);
                ps.setObject(7, show ? 1 : null);
                ps.setObject(8, show ? 2 : null);
                ps.executeUpdate();
            }
            return null;
        });
        return id;
    }

    private String song(String title) throws SQLException {
        return item("audio", "audio", title);
    }

    private void sql(String sql, Object... params) throws SQLException {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                ps.executeUpdate();
            }
            return null;
        });
    }

    private long v(Actor.User user) throws SQLException {
        return sync.libraryVersion(user.userId());
    }

    private long pv(Actor.User owner, String playlistId) throws SQLException {
        return playlists.version(owner.userId(), playlistId);
    }

    /** All changes since {@code since}, through every page. */
    private All all(Actor.User user, long since, int limit) throws SQLException {
        All out = new All();
        String cursor = null;
        long at = -1;
        do {
            LibrarySync.Changes page = sync.changes(user.userId(), since, cursor, limit);
            assertFalse(page.full());
            if (at < 0) {
                at = page.libraryVersion();
                out.removed.addAll(page.removed());
            } else {
                assertEquals(at, page.libraryVersion(), "every page names the first page's version");
                assertTrue(page.removed().isEmpty(), "removals come on the first page");
            }
            for (Library.Entry e : page.upserted()) {
                out.upserted.add(e.item().id());
            }
            out.pages++;
            cursor = page.nextCursor();
        } while (cursor != null);
        out.version = at;
        return out;
    }

    private static final class All {
        final List<String> upserted = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        long version;
        int pages;
    }

    private All all(Actor.User user, long since) throws SQLException {
        return all(user, since, LibrarySync.CHANGES_MAX);
    }

    // ------------------------------------------------------------------ library write paths

    @Test
    void aNewUserStartsAtTheFirstVersionWithNothingToSync() throws Exception {
        assertEquals(LibrarySync.FIRST_VERSION, v(alice));
        All all = all(alice, LibrarySync.FIRST_VERSION);
        assertTrue(all.upserted.isEmpty());
        assertTrue(all.removed.isEmpty());
    }

    @Test
    void libraryAddMovesOnlyThatUsersVersion() throws Exception {
        String s = song("A");
        long a0 = v(alice);
        long b0 = v(bob);
        library.add(alice, s, NO_CHECK);
        assertTrue(v(alice) > a0);
        assertEquals(b0, v(bob));
        assertEquals(List.of(s), all(alice, a0).upserted);
        // Adding again changes nothing.
        long a1 = v(alice);
        library.add(alice, s, NO_CHECK);
        assertEquals(a1, v(alice));
    }

    @Test
    void addRequestedAndInsertOrIgnore() throws Exception {
        String s = song("Requested");
        long a0 = v(alice);
        assertTrue(library.addRequested(alice.userId(), s, Library.VIA_YOUTUBE));
        long a1 = v(alice);
        assertTrue(a1 > a0);
        // A second insert that is ignored (guest merge, uploads and imports use the same
        // insert-or-ignore) moves nothing.
        assertFalse(library.addRequested(alice.userId(), s, Library.VIA_UPLOAD));
        assertEquals(a1, v(alice));
    }

    @Test
    void libraryRemoveReportsARemovalAndBumpsThePlaylistsThatHeldIt() throws Exception {
        String s = song("A");
        String keep = song("B");
        String pl = playlists.create(alice.userId(), "Mix", null).id();
        String other = playlists.create(alice.userId(), "Other", null).id();
        playlists.add(alice, pl, s, null, NO_CHECK);
        playlists.add(alice, other, keep, null, NO_CHECK);
        long a0 = v(alice);
        long p0 = pv(alice, pl);
        long o0 = pv(alice, other);
        long b0 = v(bob);
        assertTrue(library.remove(alice.userId(), s));
        assertTrue(v(alice) > a0);
        assertTrue(pv(alice, pl) > p0);
        assertEquals(o0, pv(alice, other));
        assertEquals(b0, v(bob));
        All all = all(alice, a0);
        assertEquals(List.of(s), all.removed);
        assertTrue(all.upserted.isEmpty());
    }

    @Test
    void reAddAfterRemoveIsAnUpsertNotARemoval() throws Exception {
        String s = song("A");
        library.add(alice, s, NO_CHECK);
        long a0 = v(alice);
        library.remove(alice.userId(), s);
        long a1 = v(alice);
        library.add(alice, s, NO_CHECK);
        All fromBefore = all(alice, a0);
        assertEquals(List.of(s), fromBefore.upserted);
        assertTrue(fromBefore.removed.isEmpty());
        All fromBetween = all(alice, a1);
        assertEquals(List.of(s), fromBetween.upserted);
        assertTrue(fromBetween.removed.isEmpty());
    }

    @Test
    void anItemChangeMovesEveryLibraryAndPlaylistHoldingItAndNoOther() throws Exception {
        String s = song("Shared");
        library.add(alice, s, NO_CHECK);
        library.add(bob, s, NO_CHECK);
        library.add(carol, song("Carol's"), NO_CHECK);
        String pl = playlists.create(bob.userId(), "Bob's", null).id();
        playlists.add(bob, pl, s, null, NO_CHECK);
        String unrelated = playlists.create(bob.userId(), "Empty", null).id();
        long a0 = v(alice);
        long b0 = v(bob);
        long c0 = v(carol);
        long p0 = pv(bob, pl);
        long u0 = pv(bob, unrelated);
        // Item edit (PATCH /api/items/{id}).
        items.update(alice, s, new Items.Edit("Renamed", null, false, null, false), new Items.Rights(false, false),
                null);
        assertTrue(v(alice) > a0);
        assertTrue(v(bob) > b0);
        assertEquals(c0, v(carol));
        assertTrue(pv(bob, pl) > p0);
        assertEquals(u0, pv(bob, unrelated));
        All all = all(alice, a0);
        assertEquals(List.of(s), all.upserted);
        assertEquals("Renamed", library.get(alice.userId(), s).item().title());
        assertEquals("Renamed", playlists.get(bob.userId(), pl).entries().get(0).item().title());
    }

    /**
     * Every items column the rows show, as the write paths set it: ingest status changes, a
     * (re-)encode (kind, duration, media_version, which also names the cover), classification
     * (media type, show details), a purge or refetch (status), tag edits (artists).
     */
    @Test
    void everyShownItemColumnMovesTheVersion() throws Exception {
        String s = item("video", "music_video", "Clip");
        library.add(alice, s, Classify.Classification.LEAVE, NO_CHECK);
        String pl = playlists.create(alice.userId(), "P", null).id();
        playlists.add(alice, pl, s, null, NO_CHECK);
        Map<String, Object[]> updates = new java.util.LinkedHashMap<>();
        updates.put("status processing", new Object[]{"UPDATE items SET status = 'processing' WHERE id = ?"});
        updates.put("status ready", new Object[]{"UPDATE items SET status = 'ready' WHERE id = ?"});
        updates.put("status failed", new Object[]{"UPDATE items SET status = 'failed', error = 'x' WHERE id = ?"});
        updates.put("status purged", new Object[]{"UPDATE items SET status = 'purged', purged_at = 5 WHERE id = ?"});
        updates.put("refetch", new Object[]{"UPDATE items SET status = 'pending' WHERE id = ?"});
        updates.put("kind", new Object[]{"UPDATE items SET kind = 'audio' WHERE id = ?"});
        updates.put("duration", new Object[]{"UPDATE items SET duration_ms = 2000 WHERE id = ?"});
        updates.put("media_version", new Object[]{"UPDATE items SET media_version = 3 WHERE id = ?"});
        updates.put("media_type", new Object[]{"UPDATE items SET media_type = 'movie' WHERE id = ?"});
        updates.put("show", new Object[]{"UPDATE items SET media_type = 'show', show_name = 'S', season_number = 1,"
                + " episode_number = 1 WHERE id = ?"});
        updates.put("episode", new Object[]{"UPDATE items SET episode_number = 2 WHERE id = ?"});
        updates.put("season", new Object[]{"UPDATE items SET season_number = 2 WHERE id = ?"});
        updates.put("show name", new Object[]{"UPDATE items SET show_name = 'T' WHERE id = ?"});
        updates.put("title", new Object[]{"UPDATE items SET title = 'T2' WHERE id = ?"});
        updates.put("artist", new Object[]{"UPDATE items SET artist = 'A2' WHERE id = ?"});
        updates.put("artists", new Object[]{"UPDATE items SET artists_json = '[\"A\",\"B\"]' WHERE id = ?"});
        updates.put("album", new Object[]{"UPDATE items SET album = 'L2' WHERE id = ?"});
        updates.put("source/youtube id", new Object[]{"UPDATE items SET source = 'youtube', youtube_id = 'abcdefghijk'"
                + " WHERE id = ?"});
        for (Map.Entry<String, Object[]> u : updates.entrySet()) {
            long a0 = v(alice);
            long p0 = pv(alice, pl);
            long b0 = v(bob);
            sql((String) u.getValue()[0], s);
            assertTrue(v(alice) > a0, u.getKey());
            assertTrue(pv(alice, pl) > p0, u.getKey());
            assertEquals(b0, v(bob), u.getKey());
            assertEquals(List.of(s), all(alice, a0).upserted, u.getKey());
        }
    }

    @Test
    void columnsTheRowsDontShowMoveNothing() throws Exception {
        String s = song("A");
        library.add(alice, s, NO_CHECK);
        String pl = playlists.create(alice.userId(), "P", null).id();
        playlists.add(alice, pl, s, null, NO_CHECK);
        long a0 = v(alice);
        long p0 = pv(alice, pl);
        for (String update : List.of("UPDATE items SET last_viewed_at = 9 WHERE id = ?",
                "UPDATE items SET last_referenced_at = 9 WHERE id = ?",
                "UPDATE items SET pinned_at = 9, pinned_by_user_id = NULL WHERE id = ?",
                "UPDATE items SET metadata_json = '{}' WHERE id = ?",
                "UPDATE items SET cover_bars_checked = 0 WHERE id = ?",
                "UPDATE items SET original_cleaned = 1 WHERE id = ?",
                "UPDATE items SET title = 'A' WHERE id = ?")) {
            sql(update, s);
            assertEquals(a0, v(alice), update);
            assertEquals(p0, pv(alice, pl), update);
        }
        assertTrue(all(alice, a0).upserted.isEmpty());
    }

    @Test
    void purgeAndDeleteRecord() throws Exception {
        String s = song("A");
        library.add(alice, s, NO_CHECK);
        library.add(bob, s, NO_CHECK);
        long a0 = v(alice);
        items.purge(s, (c, i, st) -> {
        });
        assertTrue(v(alice) > a0);
        assertEquals(List.of(s), all(alice, a0).upserted);
        assertEquals("purged", library.get(alice.userId(), s).item().status());
        long a1 = v(alice);
        long b1 = v(bob);
        items.deleteRecord(alice, s, null);
        assertTrue(v(alice) > a1);
        assertTrue(v(bob) > b1);
        All all = all(alice, a1);
        assertEquals(List.of(s), all.removed);
        assertTrue(all.upserted.isEmpty());
    }

    @Test
    void accountDeletionAndLibraryImportRows() throws Exception {
        String s = song("A");
        library.add(alice, s, NO_CHECK);
        library.add(bob, s, NO_CHECK);
        // The library import moves added_at to the imported date.
        long a0 = v(alice);
        long b0 = v(bob);
        sql("UPDATE library_entries SET added_at = 42 WHERE user_id = ? AND item_id = ?", alice.userId(), s);
        assertTrue(v(alice) > a0);
        assertEquals(b0, v(bob));
        assertEquals(List.of(s), all(alice, a0).upserted);
        // Account deletion empties the library (AccountDeletion's statement).
        long b1 = v(bob);
        sql("DELETE FROM library_entries WHERE user_id = ?", bob.userId());
        assertTrue(v(bob) > b1);
        assertEquals(List.of(s), all(bob, b1).removed);
        // Purging the user row: tombstones and floors without a user go with the next sweep.
        sql("DELETE FROM users WHERE id = ?", bob.userId());
        sync.sweep();
        assertEquals(0, count("SELECT COUNT(*) FROM library_removals WHERE user_id = ?", bob.userId()));
    }

    private int count(String sql, String param) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, param);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    // ------------------------------------------------------------------ playlists

    @Test
    void playlistWritePathsMoveOnlyThatPlaylist() throws Exception {
        String a = song("A");
        String b = song("B");
        Playlists.Playlist created = playlists.create(alice.userId(), "Mix", null);
        String pl = created.id();
        assertEquals(created.version(), pv(alice, pl));
        String other = playlists.create(alice.userId(), "Other", null).id();
        String bobs = playlists.create(bob.userId(), "Bob's", null).id();

        List<String> steps = new ArrayList<>();
        long[] last = {pv(alice, pl), pv(alice, other), pv(bob, bobs)};
        Step check = name -> {
            long now = pv(alice, pl);
            assertTrue(now > last[0], name);
            assertEquals(last[1], pv(alice, other), name);
            assertEquals(last[2], pv(bob, bobs), name);
            last[0] = now;
            steps.add(name);
        };
        Playlists.Playlist renamed = playlists.update(alice.userId(), pl, new Playlists.Edit("Mix 2", null, false));
        assertEquals(renamed.version(), pv(alice, pl));
        check.done("rename");
        playlists.update(alice.userId(), pl, new Playlists.Edit(null, "Words", false));
        check.done("description");
        Playlists.Entry ea = playlists.add(alice, pl, a, null, NO_CHECK);
        check.done("add");
        Playlists.Entry eb = playlists.add(alice, pl, b, null, NO_CHECK);
        check.done("add 2");
        playlists.move(alice.userId(), pl, eb.id(), ea.id());
        check.done("move");
        playlists.moveEntries(alice.userId(), pl, List.of(ea.id()), eb.id());
        check.done("move many");
        playlists.remove(alice.userId(), pl, ea.id());
        check.done("remove entry");
        sql("UPDATE items SET title = 'B2' WHERE id = ?", b);
        check.done("item edit");
        assertEquals(8, steps.size());
        // Reordering the user's playlists doesn't change any playlist's contents.
        long before = pv(alice, pl);
        playlists.movePlaylists(alice.userId(), List.of(other), pl);
        assertEquals(before, pv(alice, pl));
        assertEquals(last[1], pv(alice, other));
        // The served object carries the same version.
        assertEquals(pv(alice, pl), playlists.get(alice.userId(), pl).version());
        assertTrue(playlists.delete(alice.userId(), pl));
        assertThrows(HttpError.class, () -> pv(alice, pl));
    }

    @FunctionalInterface
    private interface Step {
        void done(String name) throws Exception;
    }

    @Test
    void likesMoveLikedSongs() throws Exception {
        String s = song("A");
        playlists.like(alice, s, null, NO_CHECK);
        Playlists.PlaylistPage likes = playlists.likes(alice.userId());
        long l0 = likes.version();
        assertEquals(l0, pv(alice, likes.id()));
        String t = song("B");
        long a0 = v(alice);
        playlists.like(alice, t, null, NO_CHECK);
        long l1 = pv(alice, likes.id());
        assertTrue(l1 > l0);
        assertTrue(v(alice) > a0, "a like also adds to the library");
        assertTrue(playlists.unlike(alice.userId(), s));
        assertTrue(pv(alice, likes.id()) > l1);
        assertFalse(playlists.liked(alice.userId(), s));
    }

    @Test
    void versionsOnlyGrowAcrossUsersAndPlaylists() throws Exception {
        // One server-wide counter: a new playlist never repeats a number another one had.
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            Playlists.Playlist p = playlists.create(i % 2 == 0 ? alice.userId() : bob.userId(), "P" + i, null);
            assertTrue(seen.add(p.version()), "repeated " + p.version());
        }
    }

    // ------------------------------------------------------------------ changes

    @Test
    void changesCoverEveryMediaTypeAndPage() throws Exception {
        long a0 = v(alice);
        List<String> added = new ArrayList<>();
        for (String[] t : List.of(new String[]{"audio", "audio"}, new String[]{"video", "music_video"},
                new String[]{"video", "movie"}, new String[]{"video", "show"}, new String[]{"video", "video"},
                new String[]{"video", "uncategorized"}, new String[]{"video", "audio"})) {
            String id = item(t[0], t[1], t[1]);
            library.add(alice, id, Classify.Classification.LEAVE, NO_CHECK);
            added.add(id);
        }
        All one = all(alice, a0);
        assertEquals(added, one.upserted);
        assertEquals(1, one.pages);
        All paged = all(alice, a0, 2);
        assertEquals(added, paged.upserted, "oldest change first, every entry once");
        assertEquals(4, paged.pages);
        assertEquals(v(alice), paged.version);
        // The entries are GET /api/library's.
        LibrarySync.Changes first = sync.changes(alice.userId(), a0, null, 10);
        for (Library.Entry e : first.upserted()) {
            assertEquals(library.get(alice.userId(), e.item().id()), e);
        }
        Library.Entry show = first.upserted().get(3);
        assertNotNull(show.item().show());
        assertTrue(first.upserted().get(6).item().presentAsAudio());
    }

    @Test
    void aChangeDuringPagingIsLeftForTheNextSync() throws Exception {
        long a0 = v(alice);
        String x = song("X");
        String y = song("Y");
        String z = song("Z");
        for (String s : List.of(x, y, z)) {
            library.add(alice, s, NO_CHECK);
        }
        LibrarySync.Changes page1 = sync.changes(alice.userId(), a0, null, 1);
        assertEquals(List.of(x), page1.upserted().stream().map(e -> e.item().id()).toList());
        // z changes (and a new item comes) while the app pages: this sync stops at its version.
        sql("UPDATE items SET title = 'Z2' WHERE id = ?", z);
        String w = song("W");
        library.add(alice, w, NO_CHECK);
        List<String> rest = new ArrayList<>();
        String cursor = page1.nextCursor();
        while (cursor != null) {
            LibrarySync.Changes p = sync.changes(alice.userId(), a0, cursor, 1);
            assertEquals(page1.libraryVersion(), p.libraryVersion());
            p.upserted().forEach(e -> rest.add(e.item().id()));
            cursor = p.nextCursor();
        }
        assertEquals(List.of(y), rest);
        All next = all(alice, page1.libraryVersion());
        assertEquals(List.of(z, w), next.upserted);
    }

    @Test
    void fullWhenSinceIsUnknownInTheFutureOrSweptAway() throws Exception {
        String s = song("A");
        library.add(alice, s, NO_CHECK);
        long now = v(alice);
        for (long since : new long[]{0, -5, now + 1}) {
            LibrarySync.Changes c = sync.changes(alice.userId(), since, null, 10);
            assertTrue(c.full(), "since " + since);
            assertEquals(now, c.libraryVersion());
            assertNull(c.upserted());
            assertNull(c.removed());
        }
        assertFalse(sync.changes(alice.userId(), now, null, 10).full());
        // A removal, then its tombstone grows old and is swept: an older since can't be answered.
        long before = v(alice);
        library.remove(alice.userId(), s);
        long afterRemoval = v(alice);
        String t = song("B");
        library.add(bob, t, NO_CHECK);
        sql("UPDATE library_removals SET removed_at = 1");
        assertEquals(1, sync.sweep());
        assertEquals(afterRemoval, v(alice), "the floor keeps the version");
        assertTrue(sync.changes(alice.userId(), before, null, 10).full());
        assertFalse(sync.changes(alice.userId(), afterRemoval, null, 10).full());
        assertFalse(sync.changes(bob.userId(), LibrarySync.FIRST_VERSION, null, 10).full(),
                "another user's floor is their own");
        // A recent tombstone stays.
        library.add(alice, s, NO_CHECK);
        library.remove(alice.userId(), s);
        assertEquals(0, sync.sweep());
    }

    @Test
    void malformedCursors() throws Exception {
        long a0 = v(alice);
        for (String bad : List.of("x", "1_2", "1_2_3_notanid", a0 + "_" + a0 + "_" + UuidV7.newId(),
                (a0 + 5) + "_" + (a0 + 9) + "_" + a0 + "_" + UuidV7.newId(),
                a0 + "_" + a0 + "_" + (a0 + 1) + "_" + UuidV7.newId(),
                (a0 + 9) + "_" + (a0 + 5) + "_" + (a0 + 1) + "_" + UuidV7.newId())) {
            HttpError e = assertThrows(HttpError.class, () -> sync.changes(alice.userId(), a0, bad, 10), bad);
            assertEquals("invalid_cursor", e.code(), bad);
        }
    }
}
