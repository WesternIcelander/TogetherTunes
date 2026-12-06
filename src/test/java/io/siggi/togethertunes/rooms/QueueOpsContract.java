package io.siggi.togethertunes.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.TestUploads;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.ingest.Tools;
import io.siggi.togethertunes.library.Playlists;
import io.siggi.togethertunes.library.Uploads;
import io.siggi.togethertunes.library.YoutubeImports;
import io.siggi.togethertunes.settings.GuestIdentity;
import io.siggi.togethertunes.settings.Settings;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The queue operations on a real database ({@link QueueOps} through {@link RoomQueue}): add by
 * item, upload and YouTube link (cached, so no yt-dlp), suggestions in {@code owner} mode,
 * {@code requestsPerActor} and {@code noRepeatWindow}, addPlaylist with and without shuffle,
 * remove, move (incl. renumbering), and play / pause / seek / next / previous with their
 * permissions, all surviving a reload from the database.
 */
abstract class QueueOpsContract {
    private static final long T0 = 1_800_000_000_000L;

    @TempDir
    Path dir;

    private final TestClock clock = new TestClock(T0);
    private Database db;
    private RoomRegistry registry;
    private RoomQueue queue;
    private Settings settings;
    private Playlists playlists;
    private YoutubeImports youtube;
    private Uploads uploads;
    private Permissions permissions;
    private String roomId;
    private String aliceId;
    private String bobId;
    private String carolId;
    private String guestId;
    private Actor.User aliceActor;
    private Actor.User bobActor;
    private Actor.Guest guestActor;
    private RoomActor owner;
    private RoomActor bob;
    private RoomActor carol;
    private RoomActor guest;

    protected abstract Database open() throws SQLException;

    @BeforeEach
    void setUp() throws Exception {
        db = open();
        MigrationRunner.migrate(db);
        BuiltinRoles.ensure(db);
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL",
                "https://tunes.example"), 4, dir).load(null).config();
        settings = new Settings(db, config);
        permissions = new Permissions(db, settings);
        Rooms rooms = new Rooms(db, permissions, clock);
        Accounts accounts = new Accounts(db, new Passwords(new Passwords.Params(64, 1, 1)), clock);
        aliceId = accounts.createLocal("alice", "Alice", "alice-password", false, null, "account.register").id();
        bobId = accounts.createLocal("bob", "Bob", "bob-password1", false, null, "account.register").id();
        carolId = accounts.createLocal("carol", "Carol", "carol-password", false, null, "account.register").id();
        guestId = UuidV7.newId();
        sql("INSERT INTO guests (id, kind, key_hash, display_name, created_at, last_seen_at)"
                + " VALUES (?, 'cookie', ?, 'Quiet Walrus', 1, 1)", guestId, "hash-" + guestId);
        aliceActor = new Actor.User(aliceId, "s-alice", Actor.Via.BEARER);
        bobActor = new Actor.User(bobId, "s-bob", Actor.Via.BEARER);
        guestActor = new Actor.Guest(guestId, GuestIdentity.COOKIE, false);
        roomId = rooms.create(aliceActor, "Party", null, null, null, "203.0.113.9").id();
        owner = RoomActor.user(aliceId, Rooms.Role.OWNER);
        bob = RoomActor.user(bobId, Rooms.Role.MEMBER);
        carol = RoomActor.user(carolId, null);
        guest = RoomActor.guest(guestId, true, true);
        // No yt-dlp: only cached YouTube items work, which is what these tests use.
        Tools tools = new Tools("ffmpeg", "ffprobe");
        youtube = TestUploads.youtube(db, config, io.siggi.togethertunes.youtube.YoutubeService.none(), clock);
        playlists = new Playlists(db, youtube, clock);
        registry = new RoomRegistry(db, clock, PackagerHook.NONE);
        uploads = TestUploads.uploads(db, dir, config, tools, clock);
        queue = new RoomQueue(registry, db, uploads, youtube, playlists, TestUploads.policy(permissions, settings),
                new Random(42));
    }

    @AfterEach
    void tearDown() {
        if (registry != null) {
            registry.close();
        }
        if (db != null) {
            db.close();
        }
    }

    private void reload() {
        registry.close();
        registry = new RoomRegistry(db, clock, PackagerHook.NONE);
        queue = new RoomQueue(registry, db, uploads, youtube, playlists, TestUploads.policy(permissions, settings),
                new Random(42));
    }

    /** A 60 s item with this status (an upload, or a YouTube item with {@code youtubeId}). */
    private String item(String status, String youtubeId) throws SQLException {
        String id = UuidV7.newId();
        sql("INSERT INTO items (id, kind, title, source, youtube_id, added_by_user_id, added_at, status,"
                + " output_profile, last_referenced_at, duration_ms) VALUES (?, 'audio', 'Song', ?, ?, ?, 1, ?,"
                + " '720p30', 1, 60000)", id, youtubeId == null ? "upload" : "youtube", youtubeId, aliceId, status);
        // In the owner's library (the room's default request search finds it).
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 1, 'upload')", aliceId, id);
        return id;
    }

    private String ready() throws SQLException {
        return item("ready", null);
    }

    private void sql(String statement, Object... args) throws SQLException {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(statement)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                ps.executeUpdate();
            }
            return null;
        });
    }

    private List<Object> row(String query, Object... args) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(query)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Object> out = new ArrayList<>();
                    while (rs.next()) {
                        for (int col = 1; col <= rs.getMetaData().getColumnCount(); col++) {
                            out.add(rs.getObject(col));
                        }
                    }
                    return out;
                }
            }
        });
    }

    private String stateOf(String entryId) throws SQLException {
        return (String) row("SELECT state FROM queue_entries WHERE id = ?", entryId).get(0);
    }

    private void settings(String json) throws Exception {
        sql("UPDATE rooms SET settings_json = ? WHERE id = ?", json, roomId);
        reload();
    }

    private void mode(String mode) throws Exception {
        sql("UPDATE rooms SET control_mode = ? WHERE id = ?", mode, roomId);
        reload();
    }

    private <T> T call(RoomMutation<T> m) throws Exception {
        return registry.call(roomId, m);
    }

    private List<String> order() throws Exception {
        return call(tx -> Playback.playOrder(tx.state()).stream().map(QueueEntry::id).toList());
    }

    private String current() throws Exception {
        return call(tx -> tx.state().current() == null ? null : tx.state().current().id());
    }

    private Timeline timeline() throws Exception {
        return call(tx -> tx.state().timeline());
    }

    private String add(RoomActor a, String itemId) throws Exception {
        return queue.add(roomId, actorOf(a), a, RoomQueue.Source.item(itemId)).entryId();
    }

    private Actor actorOf(RoomActor a) {
        if (!a.identified()) {
            return new Actor.Anonymous();
        }
        if (a.guestId() != null) {
            return guestActor;
        }
        if (aliceId.equals(a.userId())) {
            return aliceActor;
        }
        if (bobId.equals(a.userId())) {
            return bobActor;
        }
        return new Actor.User(a.userId(), "s", Actor.Via.BEARER);
    }

    private interface Op {
        void run() throws Exception;
    }

    private String refused(Op op) {
        return assertThrows(HttpError.class, op::run).code();
    }

    @Test
    void addQueuesAtTheEndAndStartsAnIdleRoom() throws Exception {
        String i1 = ready();
        String i2 = ready();
        String i3 = item("processing", null);
        QueueOps.Added a1 = queue.add(roomId, bobActor, bob, RoomQueue.Source.item(i1));
        assertEquals(QueueEntry.State.QUEUED, a1.state());
        assertEquals(a1.entryId(), current(), "an idle room starts the first ready entry");
        assertEquals("playing", stateOf(a1.entryId()));
        clock.advance(1);
        String e2 = add(guest, i2);
        clock.advance(1);
        String e3 = add(bob, i3);
        assertEquals(List.of(e2, e3), order());
        assertEquals(List.of(clock.millis()), row("SELECT last_referenced_at FROM items WHERE id = ?", i3)
                .stream().map(o -> ((Number) o).longValue()).toList(), "adding references the item");
        assertEquals(List.of(guestId), row("SELECT added_by_guest_id FROM queue_entries WHERE id = ?", e2));

        reload();
        assertEquals(List.of(e2, e3), order(), "entries survive a reload");
        assertEquals(a1.entryId(), current());

        // Refusals.
        assertEquals("identity_required", refused(() -> add(RoomActor.ANONYMOUS, i1)));
        assertEquals("cannot_request", refused(() -> add(RoomActor.guest(guestId, false, true), i1)));
        assertEquals("cannot_request", refused(() -> add(RoomActor.user(carolId, Rooms.Role.BANNED), i1)));
        assertEquals("item_not_found", refused(() -> add(owner, UuidV7.newId())));
        assertEquals("item_not_found", refused(() -> add(owner, "not-an-id")));
        assertEquals("item_failed", refused(() -> add(owner, item("failed", null))));
        assertEquals("media_expired", refused(() -> add(owner, item("purged", null))));
        assertEquals("invalid_source", refused(() -> queue.add(roomId, aliceActor, owner,
                new RoomQueue.Source(i1, "x", null))));
        // A guest needs the capability of the request path it uses (server AND room setting).
        RoomActor uploadOnly = new RoomActor(null, guestId, null, false, true, false, true);
        assertEquals("guest_library_requests_disabled", refused(() -> add(uploadOnly, i1)));
        assertEquals("guest_youtube_disabled", refused(() -> queue.add(roomId, guestActor, uploadOnly,
                RoomQueue.Source.youtube("https://youtu.be/dQw4w9WgXcQ"))));
        RoomActor libraryOnly = new RoomActor(null, guestId, null, true, false, false, true);
        assertEquals("guest_uploads_disabled", refused(() -> queue.add(roomId, guestActor, libraryOnly,
                RoomQueue.Source.upload(UuidV7.newId()))));
    }

    @Test
    void anyItemOnTheServerMayBeRequestedById() throws Exception {
        settings("{\"requestsPerActor\":100}");
        String bobs = ready();
        sql("DELETE FROM library_entries WHERE item_id = ?", bobs);
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 1, 'upload')", bobId, bobs);
        String orphan = ready();
        sql("DELETE FROM library_entries WHERE item_id = ?", orphan);
        // not in the owner's library: anyone who may request gets it (no scope check)
        assertEquals(add(carol, bobs), current());
        assertEquals("recently_played", refused(() -> add(guest, bobs)), "noRepeatWindow still applies");
        add(guest, orphan);
        add(bob, orphan);
        // unknown, purged upload: the item's own rules
        assertEquals("item_not_found", refused(() -> add(bob, UuidV7.newId())));
        String purgedUpload = item("purged", null);
        sql("DELETE FROM library_entries WHERE item_id = ?", purgedUpload);
        assertEquals("media_expired", refused(() -> add(guest, purgedUpload)));
        // the other request rules stay: noRepeatWindow, requestsPerActor, guest capability
        settings("{\"requestsPerActor\":1}");
        assertEquals("request_limit", refused(() -> add(bob, ready())));
        RoomActor uploadOnly = new RoomActor(null, guestId, null, false, true, false, true);
        assertEquals("guest_library_requests_disabled", refused(() -> add(uploadOnly, bobs)));
    }

    @Test
    void libraryRequestsOffLeavesYoutubeLinksAndUploads() throws Exception {
        String owners = ready();
        String yt = item("ready", "dQw4w9WgXcQ");
        settings("{\"libraryRequests\":false,\"requestsPerActor\":100}");
        assertEquals("library_requests_off", refused(() -> add(bob, owners)));
        assertEquals("library_requests_off", refused(() -> add(guest, owners)));
        assertEquals("library_requests_off", refused(() -> add(carol, yt)), "not by id, even a YouTube item");
        // a YouTube link already on the server still works: they knew the link
        assertEquals(yt, queue.add(roomId, bobActor, bob, RoomQueue.Source.youtube("https://youtu.be/dQw4w9WgXcQ"))
                .itemId());
        // uploads need library requests: off with them (the pre-check would let a content ID stand in for one)
        String done = UuidV7.newId();
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'a.mp3', 10, 1, 1, ?)", done, bobId, owners);
        assertEquals("upload_requests_off", refused(() -> queue.add(roomId, bobActor, bob, RoomQueue.Source.upload(done))));
        // owner and moderators are unaffected
        add(owner, ready());
        add(RoomActor.user(carolId, Rooms.Role.MODERATOR), ready());
    }

    /** {@code uploadRequests} off: only the owner and moderators request by upload; library requests stay. */
    @Test
    void uploadRequestsOffRefusesUploadsFromOthers() throws Exception {
        String item = ready();
        settings("{\"uploadRequests\":false,\"requestsPerActor\":100}");
        String bobs = UuidV7.newId();
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'a.mp3', 10, 1, 1, ?)", bobs, bobId, item);
        assertEquals("upload_requests_off", refused(() -> queue.add(roomId, bobActor, bob, RoomQueue.Source.upload(bobs))));
        add(bob, ready());
        String carols = UuidV7.newId();
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'b.mp3', 10, 1, 1, ?)", carols, carolId, ready());
        RoomActor moderator = RoomActor.user(carolId, Rooms.Role.MODERATOR);
        assertNotNull(queue.add(roomId, new Actor.User(carolId, "s-carol", Actor.Via.BEARER), moderator,
                RoomQueue.Source.upload(carols)).itemId(), "moderators unaffected");
    }

    @Test
    void ownerModeTurnsRequestsIntoSuggestions() throws Exception {
        mode("owner");
        String s = add(bob, ready());
        assertEquals("suggested", stateOf(s));
        assertNull(current(), "a suggestion doesn't start the room");
        assertEquals(List.of(), order());
        String q = add(owner, ready());
        assertEquals(q, current(), "the owner adds to the queue");
        reload();
        assertEquals(List.of(s), call(tx -> tx.state().suggestions().stream().map(QueueEntry::id).toList()));
    }

    @Test
    void requestModeQueuesRequestsDirectlyAndLeavesTheQueueToTheOwnerAndModerators() throws Exception {
        // A suggestion left from owner mode stays pending in request mode and can still be accepted.
        mode("owner");
        String pending = add(bob, ready());
        assertEquals("suggested", stateOf(pending));
        mode("request");
        assertEquals(List.of(pending), call(tx -> tx.state().suggestions().stream().map(QueueEntry::id).toList()));

        String first = add(owner, ready());
        assertEquals(first, current());
        String byBob = add(bob, ready());
        String byGuest = add(guest, ready());
        assertEquals("queued", stateOf(byBob), "a member's request goes straight into the queue");
        assertEquals("queued", stateOf(byGuest));
        assertEquals(List.of(byBob, byGuest), order(), "at the end of the manual section");
        settings("{\"requestsPerActor\":1}");
        assertEquals("request_limit", refused(() -> add(bob, ready())), "the request limits still apply");
        settings("{}");

        // Members don't reorder, remove others' entries, skip or control playback.
        assertEquals("forbidden", refused(() -> queue.move(roomId, bob, byGuest, byBob)));
        assertEquals("forbidden", refused(() -> queue.remove(roomId, bob, byGuest)));
        assertEquals("forbidden", refused(() -> queue.next(roomId, bob)));
        assertEquals("forbidden", refused(() -> queue.pause(roomId, guest)));
        assertEquals("wrong_control_mode", refused(() -> queue.vote(roomId, bob, byGuest, 1)));
        assertEquals("wrong_control_mode", refused(() -> queue.voteSkip(roomId, bob)));
        assertEquals("forbidden", refused(() -> queue.accept(roomId, bob, pending)));

        // The owner and moderators do.
        RoomActor mod = RoomActor.user(carolId, Rooms.Role.MODERATOR);
        assertTrue(queue.move(roomId, owner, byGuest, byBob));
        assertEquals(List.of(byGuest, byBob), order());
        queue.accept(roomId, mod, pending);
        assertEquals(List.of(byGuest, byBob, pending), order(), "an accepted suggestion joins the end");
        assertEquals(List.of(), call(tx -> tx.state().suggestions()));
        queue.next(roomId, owner);
        assertEquals("skipped", stateOf(first));
        assertEquals(byGuest, current());

        // Requesters remove their own waiting entries; moderators remove anything.
        queue.remove(roomId, bob, byBob);
        assertEquals("removed", stateOf(byBob));
        String again = add(guest, ready());
        queue.remove(roomId, mod, again);
        assertEquals(List.of(pending), order());
    }

    @Test
    void requestsPerActorLimitsWaitingEntries() throws Exception {
        String playing = add(bob, ready());
        assertEquals(playing, current());
        add(bob, ready());
        add(bob, ready());
        String third = add(bob, ready());
        assertEquals("request_limit", refused(() -> add(bob, ready())), "3 waiting (the playing one doesn't count)");
        add(guest, ready()); // per actor
        add(owner, ready()); // owner and moderators are exempt
        add(owner, ready());
        add(owner, ready());
        add(owner, ready());

        // A removed entry frees a slot.
        queue.remove(roomId, bob, third);
        add(bob, ready());

        settings("{\"requestsPerActor\":1}");
        add(carol, ready());
        assertEquals("request_limit", refused(() -> add(carol, ready())));
        add(RoomActor.user(carolId, Rooms.Role.MODERATOR), ready()); // as a moderator: exempt
        add(RoomActor.user(carolId, Rooms.Role.MODERATOR), ready());
        // In owner mode suggestions count too.
        mode("owner");
        assertEquals("request_limit", refused(() -> add(carol, ready())));
        assertEquals("request_limit", refused(() -> queue.add(roomId, guestActor, guest,
                RoomQueue.Source.youtube("https://youtu.be/dQw4w9WgXcQ"))), "checked before any import");
    }

    @Test
    void noRepeatWindowRefusesRecentlyPlayedItems() throws Exception {
        String song = ready();
        add(bob, song);
        assertEquals("recently_played", refused(() -> add(bob, song)), "the current entry counts");
        add(owner, song); // owner and moderators are exempt

        settings("{\"noRepeatWindow\":2,\"requestsPerActor\":100}");
        List<String> others = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            others.add(ready());
        }
        // Clear the queue except what plays: the owner's copy of the song plays next.
        call(tx -> QueueOps.next(tx, owner)); // song (again) is current
        assertEquals("recently_played", refused(() -> add(bob, song)));
        for (String other : others) {
            add(owner, other);
        }
        clock.advance(1);
        call(tx -> QueueOps.next(tx, owner));
        assertEquals("recently_played", refused(() -> add(bob, song)), "1 entry since: still in the window of 2");
        clock.advance(1);
        call(tx -> QueueOps.next(tx, owner));
        add(bob, song); // 2 entries since: out of the window

        settings("{\"noRepeatWindow\":0,\"requestsPerActor\":100}");
        add(bob, others.get(1)); // currently playing, but the window is off
    }

    @Test
    void youtubeLinksAndUploadsBecomeEntries() throws Exception {
        String yt = item("ready", "dQw4w9WgXcQ");
        QueueOps.Added a = queue.add(roomId, bobActor, bob, RoomQueue.Source.youtube("https://youtu.be/dQw4w9WgXcQ?t=5"));
        assertEquals(yt, a.itemId(), "a cached YouTube item is reused (no yt-dlp here)");
        assertEquals(List.of(yt), row("SELECT item_id FROM library_entries WHERE user_id = ?", bobId),
                "a link request adds to the requester's library");
        assertEquals("invalid_youtube_url", refused(() -> queue.add(roomId, bobActor, bob,
                RoomQueue.Source.youtube("https://example.com/"))));
        settings.set(Settings.YTDLP_ENABLED, false);
        assertEquals("feature_disabled", refused(() -> queue.add(roomId, bobActor, bob,
                RoomQueue.Source.youtube("https://youtu.be/dQw4w9WgXcQ"))));
        settings.set(Settings.YTDLP_ENABLED, true);

        // A purged YouTube item added by id is fetched again (a refetch job), and queued as pending.
        String purged = item("purged", "aaaaaaaaaaa");
        String e = add(bob, purged);
        assertEquals(List.of("pending"), row("SELECT status FROM items WHERE id = ?", purged));
        assertEquals(List.of("refetch"), row("SELECT kind FROM ingest_jobs WHERE item_id = ?", purged));
        assertTrue(order().contains(e));

        // Uploads: the item their complete produced, only the uploader's, only once completed.
        String uploaded = ready();
        String done = UuidV7.newId();
        String open = UuidV7.newId();
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'a.mp3', 10, 1, 1, ?)", done, bobId, uploaded);
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'b.mp3', 10, 1, 1, NULL)", open, bobId);
        assertEquals(uploaded, queue.add(roomId, bobActor, bob, RoomQueue.Source.upload(done)).itemId());
        assertEquals("upload_incomplete", refused(() -> queue.add(roomId, bobActor, bob,
                RoomQueue.Source.upload(open))));
        assertEquals("upload_not_found", refused(() -> queue.add(roomId, aliceActor, owner,
                RoomQueue.Source.upload(done))));
    }

    /** An item of {@code kind} and {@code mediaType} that alice fetched or uploaded first (not in bob's library). */
    private String typed(String kind, String mediaType, String youtubeId) throws SQLException {
        String id = UuidV7.newId();
        sql("INSERT INTO items (id, kind, title, source, youtube_id, added_by_user_id, added_at, status,"
                + " output_profile, last_referenced_at, duration_ms, media_type) VALUES (?, ?, 'Clip', ?, ?, ?, 1,"
                + " 'ready', '720p30', 1, 60000, ?)", id, kind, youtubeId == null ? "upload" : "youtube", youtubeId,
                aliceId, mediaType);
        return id;
    }

    private List<Object> bobsEntry(String itemId) throws SQLException {
        return row("SELECT via, added_at FROM library_entries WHERE user_id = ? AND item_id = ?", bobId, itemId);
    }

    @Test
    void linkAndFileRequestsAddToTheRequestersLibrary() throws Exception {
        settings("{\"noRepeatWindow\":0,\"requestsPerActor\":100}");
        // A video of unknown type goes in as it is (no classify question), the item keeps its type.
        String video = typed("video", "uncategorized", "vvvvvvvvvv1");
        queue.add(roomId, bobActor, bob, RoomQueue.Source.youtube("https://youtu.be/vvvvvvvvvv1"));
        assertEquals("youtube", bobsEntry(video).get(0));
        assertEquals(List.of("uncategorized"), row("SELECT media_type FROM items WHERE id = ?", video));
        // An audio item stays audio.
        String song = typed("audio", "audio", "aaaaaaaaaa1");
        queue.add(roomId, bobActor, bob, RoomQueue.Source.youtube("https://www.youtube.com/watch?v=aaaaaaaaaa1"));
        assertEquals("youtube", bobsEntry(song).get(0));
        assertEquals(List.of("audio"), row("SELECT media_type FROM items WHERE id = ?", song));
        // Already in the library: nothing changes.
        String known = typed("video", "music_video", "kkkkkkkkkk1");
        sql("INSERT INTO library_entries (user_id, item_id, added_at, via) VALUES (?, ?, 7, 'manual')", bobId, known);
        queue.add(roomId, bobActor, bob, RoomQueue.Source.youtube("https://youtu.be/kkkkkkkkkk1"));
        assertEquals(List.of("manual", 7L), List.of(bobsEntry(known).get(0), ((Number) bobsEntry(known).get(1)).longValue()));
        // An upload request: via upload.
        String uploaded = typed("video", "uncategorized", null);
        String done = UuidV7.newId();
        sql("INSERT INTO uploads (id, user_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'a.mp4', 10, 1, 1, ?)", done, bobId, uploaded);
        queue.add(roomId, bobActor, bob, RoomQueue.Source.upload(done));
        assertEquals("upload", bobsEntry(uploaded).get(0));
        // A request by id doesn't add.
        String byId = typed("audio", "audio", null);
        add(bob, byId);
        assertEquals(List.of(), bobsEntry(byId));
        // Guests have no library: nothing is added for anyone.
        String guestFile = typed("audio", "audio", null);
        String guestUpload = UuidV7.newId();
        sql("INSERT INTO uploads (id, guest_id, filename, size, created_at, updated_at, item_id)"
                + " VALUES (?, ?, 'g.mp3', 10, 1, 1, ?)", guestUpload, guestId, guestFile);
        queue.add(roomId, guestActor, guest, RoomQueue.Source.upload(guestUpload));
        assertEquals(List.of(), row("SELECT user_id FROM library_entries WHERE item_id = ?", guestFile));
    }

    @Test
    void addPlaylistInOrderOrShuffled() throws Exception {
        String playlistId = playlists.create(aliceId, "Mix", null).id();
        List<String> items = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String item = ready();
            items.add(item);
            playlists.add(aliceActor, playlistId, item, null, () -> {
            });
        }
        String failed = item("ready", null);
        playlists.add(aliceActor, playlistId, failed, null, () -> {
        });
        sql("UPDATE items SET status = 'failed' WHERE id = ?", failed);

        assertEquals("playlist_not_found", refused(() -> queue.addPlaylist(roomId, bobActor, bob, playlistId, false)),
                "only one's own playlists");
        assertEquals("forbidden", refused(() -> queue.addPlaylist(roomId, guestActor, guest, playlistId, false)),
                "guests have no playlists");
        assertEquals("playlist_not_found", refused(() -> queue.addPlaylist(roomId, aliceActor, owner,
                UuidV7.newId(), false)));

        QueueOps.PlaylistAdded added = queue.addPlaylist(roomId, aliceActor, owner, playlistId, false);
        assertEquals(8, added.entryIds().size());
        assertEquals(QueueEntry.State.QUEUED, added.state());
        assertEquals(1, added.skipped(), "the failed item is left out");
        assertEquals(added.entryIds().get(0), current());
        List<String> playedItems = new ArrayList<>();
        playedItems.add(call(tx -> tx.state().current().itemId()));
        playedItems.addAll(call(tx -> Playback.playOrder(tx.state()).stream().map(QueueEntry::itemId).toList()));
        assertEquals(items, playedItems, "in playlist order");

        mode("open");
        QueueOps.PlaylistAdded shuffled = queue.addPlaylist(roomId, aliceActor, owner, playlistId, true);
        List<String> shuffledItems = call(tx -> {
            List<String> out = new ArrayList<>();
            for (String id : shuffled.entryIds()) {
                out.add(tx.state().waitingEntry(id).itemId());
            }
            return out;
        });
        assertEquals(new HashSet<>(items), new HashSet<>(shuffledItems));
        assertFalse(items.equals(shuffledItems), "shuffled (seeded)");
        List<String> tail = order().subList(order().size() - 8, order().size());
        assertEquals(shuffled.entryIds(), tail, "at the end of the queue, in the shuffled order");
    }

    @Test
    void addAllOfAPlaylistByTheRequestRulesPerControlMode() throws Exception {
        String bobsList = playlists.create(bobId, "Bob's", null).id();
        List<String> items = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String item = ready();
            items.add(item);
            playlists.add(bobActor, bobsList, item, null, () -> {
            });
        }
        add(owner, items.get(0)); // playing now: within noRepeatWindow
        assertEquals(items.get(0), call(tx -> tx.state().current().itemId()));
        for (String m : List.of("owner", "request", "vote", "open")) {
            mode(m);
            settings("{\"requestsPerActor\":3,\"noRepeatWindow\":5}");
            QueueOps.PlaylistAdded added = queue.addPlaylist(roomId, bobActor, bob, bobsList, false);
            QueueEntry.State expected = m.equals("owner") ? QueueEntry.State.SUGGESTED : QueueEntry.State.QUEUED;
            assertEquals(expected, added.state(), m);
            assertEquals(3, added.entryIds().size(), m + ": up to Bob's request limit");
            assertEquals(1, added.recentlyPlayed(), m + ": the song playing now");
            assertEquals(1, added.overLimit(), m);
            assertEquals(0, added.skipped(), m);
            List<String> addedItems = call(tx -> added.entryIds().stream()
                    .map(id -> tx.state().waitingEntry(id)).map(e -> {
                        assertEquals(expected, e.state());
                        assertEquals(bobId, e.addedByUserId());
                        return e.itemId();
                    }).toList());
            assertEquals(items.subList(1, 4), addedItems, m + ": in playlist order");
            assertEquals(List.of("playlist"), row("SELECT DISTINCT via FROM queue_entries WHERE id = ?",
                    added.entryIds().get(0)));
            assertEquals("request_limit", refused(() -> queue.addPlaylist(roomId, bobActor, bob, bobsList, true)),
                    m + ": no place left");
            for (String id : added.entryIds()) {
                queue.remove(roomId, bob, id);
            }
            // shuffled: the same rules, the order shuffled
            QueueOps.PlaylistAdded shuffled = queue.addPlaylist(roomId, bobActor, bob, bobsList, true);
            assertEquals(3, shuffled.entryIds().size(), m);
            assertEquals(1, shuffled.recentlyPlayed(), m);
            assertEquals(1, shuffled.overLimit(), m);
            for (String id : shuffled.entryIds()) {
                queue.remove(roomId, bob, id);
            }
        }
        // the room settings and rights of a request
        settings("{\"libraryRequests\":false}");
        assertEquals("library_requests_off", refused(() -> queue.addPlaylist(roomId, bobActor, bob, bobsList, false)));
        settings("{}");
        assertEquals("cannot_request", refused(() -> queue.addPlaylist(roomId, bobActor,
                RoomActor.user(bobId, Rooms.Role.BANNED), bobsList, false)));
        assertEquals("identity_required", refused(() -> queue.addPlaylist(roomId, new Actor.Anonymous(),
                RoomActor.ANONYMOUS, bobsList, false)));
        // the owner and moderators: no limits
        String alicesList = playlists.create(aliceId, "Alice's", null).id();
        for (String item : items) {
            playlists.add(aliceActor, alicesList, item, null, () -> {
            });
        }
        settings("{\"requestsPerActor\":1,\"noRepeatWindow\":5}");
        QueueOps.PlaylistAdded all = queue.addPlaylist(roomId, aliceActor, owner, alicesList, false);
        assertEquals(5, all.entryIds().size());
        assertEquals(0, all.recentlyPlayed() + all.overLimit());
    }

    @Test
    void removeByRequesterModeratorsOrAnyoneInOpenMode() throws Exception {
        add(owner, ready()); // playing
        String byBob = add(bob, ready());
        String byGuest = add(guest, ready());
        assertEquals("forbidden", refused(() -> queue.remove(roomId, guest, byBob)));
        assertEquals("identity_required", refused(() -> queue.remove(roomId, RoomActor.ANONYMOUS, byBob)));
        clock.advance(10);
        queue.remove(roomId, bob, byBob);
        assertEquals("removed", stateOf(byBob));
        assertEquals(List.of(byGuest), order());
        assertEquals("entry_not_found", refused(() -> queue.remove(roomId, bob, byBob)));
        assertEquals("entry_not_found", refused(() -> queue.remove(roomId, owner, current())),
                "the current entry is skipped, not removed");

        mode("open");
        queue.remove(roomId, bob, byGuest);
        assertEquals(List.of(), order());
        reload();
        assertEquals(List.of(), order());
    }

    @Test
    void moveReordersAManualQueue() throws Exception {
        mode("open");
        add(owner, ready()); // playing
        String a = add(owner, ready());
        String b = add(owner, ready());
        String c = add(owner, ready());
        String d = add(bob, ready());
        assertTrue(queue.move(roomId, bob, d, a));
        assertEquals(List.of(d, a, b, c), order());
        assertTrue(queue.move(roomId, bob, d, null));
        assertEquals(List.of(a, b, c, d), order());
        assertFalse(queue.move(roomId, bob, d, null), "already last");
        assertFalse(queue.move(roomId, bob, a, b), "already before B");
        assertFalse(queue.move(roomId, bob, a, a));
        assertTrue(queue.move(roomId, bob, c, b));
        assertEquals(List.of(a, c, b, d), order());
        assertEquals("before_entry_not_found", refused(() -> queue.move(roomId, bob, a, UuidV7.newId())));
        assertEquals("entry_not_found", refused(() -> queue.move(roomId, bob, UuidV7.newId(), a)));
        assertEquals("cannot_request", refused(() -> queue.move(roomId, RoomActor.guest(guestId, false, true), a, b)));
        reload();
        assertEquals(List.of(a, c, b, d), order(), "positions persist");

        // No room left between two neighbours: the queue is numbered again.
        sql("UPDATE queue_entries SET position = ? WHERE id = ?", 1.0, a);
        sql("UPDATE queue_entries SET position = ? WHERE id = ?", Math.nextUp(1.0), c);
        sql("UPDATE queue_entries SET position = ? WHERE id = ?", 5.0, b);
        sql("UPDATE queue_entries SET position = ? WHERE id = ?", 6.0, d);
        reload();
        assertTrue(queue.move(roomId, bob, d, c));
        assertEquals(List.of(a, d, c, b), order());
        assertEquals(List.of(1.0, 2.0, 3.0, 4.0), List.of(a, d, c, b).stream().map(id -> {
            try {
                return ((Number) row("SELECT position FROM queue_entries WHERE id = ?", id).get(0)).doubleValue();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }).toList());

        mode("owner");
        assertEquals("forbidden", refused(() -> queue.move(roomId, bob, a, null)));
        assertTrue(queue.move(roomId, owner, a, null));
        mode("request");
        assertEquals("forbidden", refused(() -> queue.move(roomId, bob, a, null)));
        assertTrue(queue.move(roomId, owner, b, null));
        mode("vote");
        assertEquals("wrong_control_mode", refused(() -> queue.move(roomId, owner, a, null)));
    }

    @Test
    void playPauseSeekNextFollowWhoCanSkip() throws Exception {
        String e1 = add(owner, ready());
        String e2 = add(owner, ready());
        // Vote mode: owner and moderators only.
        assertEquals("forbidden", refused(() -> queue.pause(roomId, bob)));
        assertEquals("forbidden", refused(() -> queue.next(roomId, guest)));
        assertEquals("identity_required", refused(() -> queue.play(roomId, RoomActor.ANONYMOUS)));
        clock.advance(10_000);
        assertTrue(queue.pause(roomId, owner));
        assertFalse(queue.pause(roomId, owner), "already paused");
        assertEquals(new Timeline(PlaybackState.PAUSED, e1, clock.millis(), 10_000), timeline());
        queue.seek(roomId, RoomActor.user(carolId, Rooms.Role.MODERATOR), 30_000);
        assertEquals(new Timeline(PlaybackState.PAUSED, e1, clock.millis(), 30_000), timeline());
        assertEquals("invalid_position", refused(() -> queue.seek(roomId, owner, -1)));
        assertTrue(queue.play(roomId, owner));
        assertEquals(new Timeline(PlaybackState.PLAYING, e1, clock.millis(), 30_000), timeline());

        queue.next(roomId, owner);
        assertEquals("skipped", stateOf(e1));
        assertEquals(e2, current());
        queue.next(roomId, owner);
        assertNull(current());
        assertEquals("nothing_playing", refused(() -> queue.next(roomId, owner)));
        assertEquals("nothing_playing", refused(() -> queue.seek(roomId, owner, 0)));

        // Open mode: anyone with request rights.
        mode("open");
        add(bob, ready());
        assertTrue(queue.pause(roomId, bob));
        assertTrue(queue.play(roomId, guest));
        assertEquals("forbidden", refused(() -> queue.pause(roomId, RoomActor.guest(guestId, false, true))));
    }

    @Test
    void previousGoesBackOrRestarts() throws Exception {
        String e1 = add(owner, ready());
        String e2 = add(owner, ready());
        String e3 = add(owner, ready());
        clock.advance(1);
        queue.next(roomId, owner);
        assertEquals(e2, current());

        // More than 3 s in: restart the current entry.
        clock.advance(5_000);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(e2, current());
        assertEquals(new Timeline(PlaybackState.PLAYING, e2, clock.millis(), 0), timeline());

        // Within 3 s: back to E1; E2 goes to the front of the queue (in vote mode: the top pin).
        call(tx -> QueueControl.vote(tx, bob, e3, 1));
        clock.advance(1_000);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(e1, current());
        assertEquals("playing", stateOf(e1));
        assertEquals(List.of(e2, e3), order());
        assertEquals(List.of("queued", 1), List.of(stateOf(e2), ((Number) row(
                "SELECT pinned FROM queue_entries WHERE id = ?", e2).get(0)).intValue()));
        assertEquals("forbidden", refused(() -> queue.previous(roomId, bob)));

        reload();
        assertEquals(e1, current());
        assertEquals(List.of(e2, e3), order());

        // Nothing before E1 now (E2 is queued again): restart.
        clock.advance(1_000);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(e1, current());
        assertEquals(new Timeline(PlaybackState.PLAYING, e1, clock.millis(), 0), timeline());

        // A paused room stays paused when it goes back.
        clock.advance(1);
        queue.next(roomId, owner); // E2
        queue.pause(roomId, owner);
        clock.advance(1);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(new Timeline(PlaybackState.PAUSED, e1, clock.millis(), 0), timeline());

        // An idle room plays the last entry again.
        mode("open");
        call(tx -> {
            while (tx.state().current() != null) {
                QueueOps.next(tx, owner);
            }
            return null;
        });
        assertNull(current());
        String last = (String) row("SELECT id FROM queue_entries WHERE room_id = ? ORDER BY played_at DESC, id DESC"
                + " LIMIT 1", roomId).get(0);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(last, current());
    }

    private long lastReferenced(String itemId) throws SQLException {
        return ((Number) row("SELECT last_referenced_at FROM items WHERE id = ?", itemId).get(0)).longValue();
    }

    @Test
    void everyQueueEntryStateChangeTouchesItsItem() throws Exception {
        String i1 = ready();
        String i2 = ready();
        clock.advance(1_000);
        long t = clock.millis();
        String e1 = add(owner, i1); // queued, then playing (idle room)
        String e2 = add(owner, i2);
        assertEquals(List.of(t, t), List.of(lastReferenced(i1), lastReferenced(i2)), "added");

        clock.advance(1_000);
        queue.next(roomId, owner);
        assertEquals("skipped", stateOf(e1));
        assertEquals(t + 1_000, lastReferenced(i1), "skipped: no longer referenced");
        assertEquals(t + 1_000, lastReferenced(i2), "started playing");

        clock.advance(1_000);
        assertTrue(queue.previous(roomId, owner));
        assertEquals(List.of("playing", "queued"), List.of(stateOf(e1), stateOf(e2)));
        assertEquals(t + 2_000, lastReferenced(i1), "playing again: referenced again");
        assertEquals(t + 2_000, lastReferenced(i2), "back to the queue");

        clock.advance(1_000);
        call(tx -> {
            QueueOps.remove(tx, owner, e2);
            return null;
        });
        assertEquals("removed", stateOf(e2));
        assertEquals(t + 3_000, lastReferenced(i2), "removed");

        clock.advance(1_000);
        assertNull(call(tx -> Playback.advance(tx, QueueEntry.State.PLAYED)));
        assertEquals("played", stateOf(e1));
        assertEquals(t + 4_000, lastReferenced(i1), "played to the end");
        assertEquals(t + 3_000, lastReferenced(i2), "a finished entry isn't touched again");
    }

    // ------------------------------------------------------------ planned next (docs/rooms.md#planned-next)

    private PlannedNext planned() throws Exception {
        return call(tx -> tx.state().next());
    }

    /** Moves the clock and lets the executor run what is due (the commit, an overdue advance). */
    private void passTime(long ms) throws Exception {
        clock.advance(ms);
        call(tx -> {
            tx.rescheduleAdvance();
            return null;
        });
        call(tx -> null); // after the advance task the reschedule queued
    }

    @Test
    void plannedNextIsCommittedFiveSecondsBeforeTheEndAndOnlyReorderersChangeIt() throws Exception {
        mode("vote");
        String a = add(owner, ready());
        String b = add(owner, ready());
        String c = add(bob, ready());
        Timeline t = timeline();
        assertEquals(a, t.entryId());
        long end = t.anchorServerMs() + 60_000;
        // b by time added; a vote puts c first; not committed yet
        assertEquals(new PlannedNext(b, end, false), planned());
        call(tx -> QueueControl.vote(tx, guest, c, 1));
        assertEquals(new PlannedNext(c, end, false), planned());

        passTime(end - 5_000 - clock.millis());
        assertEquals(new PlannedNext(c, end, true), planned(), "committed 5 s before the end");
        // votes are still recorded but don't change it
        call(tx -> QueueControl.vote(tx, guest, c, 0));
        call(tx -> QueueControl.vote(tx, guest, b, 1));
        assertEquals(1, (int) call(tx -> tx.state().voteTotal(b)));
        assertEquals(new PlannedNext(c, end, true), planned());
        // a new request doesn't either
        String d = add(bob, ready());
        call(tx -> QueueControl.vote(tx, guest, d, 1));
        assertEquals(new PlannedNext(c, end, true), planned());
        // its requester (who may not reorder) can't withdraw it now
        assertEquals("next_committed", refused(() -> call(tx -> {
            QueueOps.remove(tx, bob, c);
            return null;
        })));
        assertEquals("queued", stateOf(c));
        // the owner pins b: worked out again and committed again
        call(tx -> QueueControl.pin(tx, owner, b, true));
        assertEquals(new PlannedNext(b, end, true), planned());

        // the advance plays it at the planned time, not when the task happens to run
        passTime(end + 300 - clock.millis());
        assertEquals(Timeline.startingAt(b, end), timeline());
        assertEquals(b, current());
        PlannedNext after = planned();
        assertNotNull(after);
        assertEquals(end + 60_000, after.startsAtServerMs());
        assertFalse(after.committed());
    }

    @Test
    void pauseAndSeekUncommitAndAReordererMayRemoveTheCommittedEntry() throws Exception {
        mode("request");
        String a = add(owner, ready());
        String b = add(bob, ready());
        String c = add(owner, ready());
        long end = timeline().anchorServerMs() + 60_000;
        passTime(end - 3_000 - clock.millis());
        assertEquals(new PlannedNext(b, end, true), planned());
        // paused: nothing planned; playing again with 3 s left: committed at once
        call(tx -> QueueOps.pause(tx, owner));
        assertNull(planned());
        call(tx -> QueueOps.play(tx, owner));
        PlannedNext p = planned();
        assertEquals(b, p.entryId());
        assertTrue(p.committed());
        // a seek that leaves more than 5 s un-commits it
        call(tx -> {
            QueueOps.seek(tx, owner, 10_000);
            return null;
        });
        assertFalse(planned().committed());
        call(tx -> {
            QueueOps.seek(tx, owner, 58_000);
            return null;
        });
        assertTrue(planned().committed());
        // bob may not reorder here: refused; the owner may: the next one is worked out again
        assertEquals("next_committed", refused(() -> call(tx -> {
            QueueOps.remove(tx, bob, b);
            return null;
        })));
        call(tx -> {
            QueueOps.remove(tx, owner, b);
            return null;
        });
        p = planned();
        assertEquals(c, p.entryId());
        assertTrue(p.committed());
        assertEquals(a, current());
    }

    @Test
    void inOpenModeAnyoneWithRequestRightsMayChangeTheCommittedEntry() throws Exception {
        mode("open");
        add(owner, ready());
        String b = add(owner, ready());
        String c = add(owner, ready());
        long end = timeline().anchorServerMs() + 60_000;
        passTime(end - 4_000 - clock.millis());
        assertEquals(new PlannedNext(b, end, true), planned());
        assertTrue((boolean) call(tx -> QueueOps.move(tx, bob, c, b)));
        assertEquals(new PlannedNext(c, end, true), planned(), "moved before it: plays next");
    }

    @Test
    void nothingIsPlannedWhenTheRoomWouldGoIdle() throws Exception {
        String a = add(owner, ready());
        assertEquals(a, current());
        assertNull(planned());
        passTime(57_000);
        assertNull(planned());
        String b = add(owner, ready());
        long end = timeline().anchorServerMs() + 60_000;
        assertEquals(new PlannedNext(b, end, true), planned(), "added with 3 s left: committed at once");
    }
}
