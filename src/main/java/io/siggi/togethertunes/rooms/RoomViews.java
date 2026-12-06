package io.siggi.togethertunes.rooms;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.siggi.togethertunes.auth.ActorRef;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.ingest.CoverThumbs;
import io.siggi.togethertunes.ingest.OriginalCleaner;
import io.siggi.togethertunes.library.Covers;
import io.siggi.togethertunes.library.MediaApi;
import io.siggi.togethertunes.library.MediaType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What the WebSocket room messages ({@code docs/api.md#websocket}) need from the database, and
 * their JSON shapes: item metadata and media URLs, the names of the users and guests who added
 * entries, and the room's recent history.
 *
 * <p>Reads only columns that hold no IP address ({@code items}, {@code users.display_name},
 * {@code guests.display_name}, {@code queue_entries}); actors are {@link ActorRef}s
 * ({@code {kind, id, name, isGuest}}).
 */
final class RoomViews {
    private static final com.google.gson.Gson SHOW_JSON = new com.google.gson.Gson();
    /** How many played or skipped entries the room state lists as {@code history}. */
    static final int HISTORY_SIZE = 20;
    private static final int IN_CHUNK = 500;

    private final Database db;
    private volatile Covers covers = Covers.ALWAYS;

    RoomViews(Database db) {
        this.db = Objects.requireNonNull(db);
    }

    /** Which media versions have a {@code cover.jpg} ({@code coverUrl} is given only for those). */
    void covers(Covers covers) {
        this.covers = Objects.requireNonNull(covers);
    }

    private volatile RoomSocket.EntryOverlay entryOverlay;

    /** The current entry's QR overlay decision ({@code current.overlay}); without it the field is left out. */
    void entryOverlay(RoomSocket.EntryOverlay entryOverlay) {
        this.entryOverlay = Objects.requireNonNull(entryOverlay);
    }

    /**
     * {@link #current(Lookup, QueueEntry)} plus {@code overlay}: the entry's QR overlay decision as
     * the stream uses it ({@code off}, {@code cards} or {@code video}), when it can be told.
     */
    JsonObject currentView(Lookup l, QueueEntry e) {
        JsonObject o = current(l, e);
        RoomSocket.EntryOverlay eo = entryOverlay;
        if (eo != null) {
            try {
                String wire = eo.overlay(e.id());
                if (wire != null) {
                    o.addProperty("overlay", wire);
                }
            } catch (SQLException | RuntimeException ex) {
                System.getLogger(RoomViews.class.getName()).log(System.Logger.Level.WARNING,
                        "Overlay decision of entry " + e.id() + ": " + ex);
            }
        }
        return o;
    }

    /**
     * An item's columns as the room messages show it. {@code presentAsAudio} is derived from the
     * media type (a video item of type {@code audio}); {@code show} only for type {@code show}.
     */
    record ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                   boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb,
                   int mediaVersion, Long audioOnlyMs, boolean hasCover, String mediaType, MediaType.Show show,
                   String album) {
        /** Without an album. */
        ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb,
                int mediaVersion, Long audioOnlyMs, boolean hasCover, String mediaType, MediaType.Show show) {
            this(id, kind, title, artist, durationMs, status, source, presentAsAudio, originalFile, originalWeb,
                    originalGainDb, mediaVersion, audioOnlyMs, hasCover, mediaType, show, null);
        }

        /** The media type from {@code kind} and {@code presentAsAudio} (tests). */
        ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb,
                int mediaVersion, Long audioOnlyMs, boolean hasCover) {
            this(id, kind, title, artist, durationMs, status, source, presentAsAudio, originalFile, originalWeb,
                    originalGainDb, mediaVersion, audioOnlyMs, hasCover,
                    MediaType.initial(kind, presentAsAudio).wire(), null);
        }

        /** With a cover (tests). */
        ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb,
                int mediaVersion, Long audioOnlyMs) {
            this(id, kind, title, artist, durationMs, status, source, presentAsAudio, originalFile, originalWeb,
                    originalGainDb, mediaVersion, audioOnlyMs, true);
        }

        ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb,
                int mediaVersion) {
            this(id, kind, title, artist, durationMs, status, source, presentAsAudio, originalFile, originalWeb,
                    originalGainDb, mediaVersion, null);
        }

        /** Version 0 (tests). */
        ItemRow(String id, String kind, String title, String artist, Long durationMs, String status, String source,
                boolean presentAsAudio, String originalFile, boolean originalWeb, Double originalGainDb) {
            this(id, kind, title, artist, durationMs, status, source, presentAsAudio, originalFile, originalWeb,
                    originalGainDb, 0);
        }
    }

    /** A played or skipped entry of the room's history. */
    record HistoryRow(String entryId, String itemId, String addedByUserId, String addedByGuestId, long addedAt,
                      String state, long playedAt, String via, String addedByName) {
        HistoryRow(String entryId, String itemId, String addedByUserId, String addedByGuestId, long addedAt,
                   String state, long playedAt) {
            this(entryId, itemId, addedByUserId, addedByGuestId, addedAt, state, playedAt, null, null);
        }
    }

    /** Items and actors looked up for one message. */
    record Lookup(Map<String, ItemRow> items, Map<String, ActorRef> actors) {
    }

    /** The room's last {@link #HISTORY_SIZE} played or skipped entries, latest first. */
    List<HistoryRow> history(String roomId) throws SQLException {
        return db.read(c -> {
            List<HistoryRow> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id, item_id, added_by_user_id, added_by_guest_id,"
                    + " added_at, state, played_at, via, added_by_name FROM queue_entries"
                    + " WHERE room_id = ? AND state IN ('played', 'skipped')"
                    + " AND played_at IS NOT NULL ORDER BY played_at DESC, id DESC LIMIT " + HISTORY_SIZE)) {
                ps.setString(1, roomId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new HistoryRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9)));
                    }
                }
            }
            return out;
        });
    }

    /** Looks up the items and adders of these entries and history rows. */
    Lookup lookup(Collection<QueueEntry> entries, Collection<HistoryRow> history) throws SQLException {
        Set<String> itemIds = new LinkedHashSet<>();
        Set<String> userIds = new LinkedHashSet<>();
        Set<String> guestIds = new LinkedHashSet<>();
        for (QueueEntry e : entries) {
            itemIds.add(e.itemId());
            add(userIds, e.addedByUserId());
            add(guestIds, e.addedByGuestId());
        }
        for (HistoryRow h : history) {
            itemIds.add(h.itemId());
            add(userIds, h.addedByUserId());
            add(guestIds, h.addedByGuestId());
        }
        Covers cv = covers;
        return db.read(c -> {
            Map<String, ItemRow> items = new HashMap<>();
            for (List<String> chunk : chunks(itemIds)) {
                try (PreparedStatement ps = c.prepareStatement("SELECT id, kind, title, artist, duration_ms, status,"
                        + " source, " + MediaType.columns(null) + ", original_file, original_web, original_gain_db,"
                        + " media_version, audio_only_ms, album, original_cleaned FROM items"
                        + " WHERE id IN (" + marks(chunk.size()) + ")")) {
                    bind(ps, chunk);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long duration = rs.getLong(5);
                            Long durationMs = rs.wasNull() ? null : duration;
                            double gain = rs.getDouble(14);
                            Double gainDb = rs.wasNull() ? null : gain;
                            long audioOnly = rs.getLong(16);
                            Long audioOnlyMs = rs.wasNull() ? null : audioOnly;
                            String id = rs.getString(1);
                            String kind = rs.getString(2);
                            String status = rs.getString(6);
                            String mediaType = MediaType.effective(kind, rs.getString(8));
                            int version = rs.getInt(15);
                            boolean hasCover = "ready".equals(status) && cv.exists(id, version);
                            int cleanedValue = rs.getInt(18);
                            Integer cleaned = rs.wasNull() ? null : cleanedValue;
                            String originalFile = rs.getString(12);
                            // an original whose personal data wasn't removed is never played
                            boolean originalWeb = rs.getInt(13) != 0 && OriginalCleaner.served(originalFile, cleaned);
                            items.put(id, new ItemRow(id, kind, rs.getString(3),
                                    rs.getString(4), durationMs, status, rs.getString(7),
                                    MediaType.presentAsAudio(kind, mediaType), originalFile, originalWeb,
                                    gainDb, version, audioOnlyMs, hasCover, mediaType, MediaType.show(rs, 8),
                                    rs.getString(17)));
                        }
                    }
                }
            }
            Map<String, ActorRef> actors = new HashMap<>();
            names(c, "users", userIds, (id, name) -> actors.put("u:" + id, ActorRef.user(id, name)));
            names(c, "guests", guestIds, (id, name) -> actors.put("g:" + id, ActorRef.guest(id, name)));
            return new Lookup(items, actors);
        });
    }

    private interface NameSink {
        void put(String id, String name);
    }

    private static void names(Connection c, String table, Set<String> ids, NameSink sink) throws SQLException {
        for (List<String> chunk : chunks(ids)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT id, display_name FROM " + table
                    + " WHERE id IN (" + marks(chunk.size()) + ")")) {
                bind(ps, chunk);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sink.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
        }
    }

    private static void add(Set<String> set, String id) {
        if (id != null) {
            set.add(id);
        }
    }

    private static List<List<String>> chunks(Collection<String> ids) {
        List<List<String>> out = new ArrayList<>();
        List<String> all = new ArrayList<>(ids);
        for (int i = 0; i < all.size(); i += IN_CHUNK) {
            out.add(all.subList(i, Math.min(all.size(), i + IN_CHUNK)));
        }
        return out;
    }

    private static String marks(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?"));
    }

    private static void bind(PreparedStatement ps, List<String> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            ps.setString(i + 1, values.get(i));
        }
    }

    // ------------------------------------------------------------------ JSON

    /**
     * An item: {@code id, kind, presentAsAudio, mediaType, show?: {name, season?, episode}, title,
     * artist?, album?, durationMs?, status}, and once it
     * is {@code ready} its media URLs: {@code coverUrl} (only if that version has a {@code cover.jpg}) with {@code coverThumbUrl} (its small thumbnail, for covers shown small), {@code audioUrl}, {@code videoUrl} (video
     * items), all of the item's current media version ({@code /media/{id}/v/{N}/…}, so a play
     * that started on it stays on it after a re-encode), and for an audio upload whose original browsers can play, {@code originalUrl} with
     * {@code originalGainDb} (the gain that brings it to the loudness of {@code audio.m4a}) and
     * {@code originalType} (for {@code canPlayType}).
     */
    static JsonObject item(Lookup l, String itemId) {
        return item(l, itemId, false);
    }

    /**
     * {@link #item(Lookup, String)} as an entry that plays audio-only ({@code audioOnly}, an
     * audio-only room, {@code docs/rooms.md#audio-only-rooms}) has it: a video has no
     * {@code videoUrl} (clients play its audio only and never fetch {@code mezz.mp4}), and when it
     * has a separate audio-only file ({@code items.audio_only_ms}), {@code audioUrl} is that file
     * ({@code audio-only.m4a}) and {@code durationMs} its length. Audio items are unchanged.
     */
    static JsonObject item(Lookup l, String itemId, boolean audioOnly) {
        JsonObject o = new JsonObject();
        o.addProperty("id", itemId);
        ItemRow r = l.items().get(itemId);
        if (r == null) {
            return o;
        }
        o.addProperty("kind", r.kind());
        o.addProperty("presentAsAudio", r.presentAsAudio());
        o.addProperty("mediaType", r.mediaType());
        if (r.show() != null) {
            o.add("show", SHOW_JSON.toJsonTree(r.show()));
        }
        o.addProperty("title", r.title());
        if (r.artist() != null) {
            o.addProperty("artist", r.artist());
        }
        if (r.album() != null && !r.album().isEmpty()) {
            o.addProperty("album", r.album());
        }
        boolean video = "video".equals(r.kind());
        boolean audioOnlyFile = audioOnly && video && r.audioOnlyMs() != null;
        if (audioOnlyFile) {
            o.addProperty("durationMs", r.audioOnlyMs());
        } else if (r.durationMs() != null) {
            o.addProperty("durationMs", r.durationMs());
        }
        o.addProperty("status", r.status());
        o.addProperty("source", r.source());
        if ("ready".equals(r.status())) {
            String base = "/media/" + r.id() + "/";
            if (r.hasCover()) {
                o.addProperty("coverUrl", MediaApi.url(r.id(), r.mediaVersion(), "cover.jpg"));
                o.addProperty("coverThumbUrl", MediaApi.url(r.id(), r.mediaVersion(), CoverThumbs.FILE));
            }
            o.addProperty("audioUrl", MediaApi.url(r.id(), r.mediaVersion(),
                    audioOnlyFile ? MediaApi.AUDIO_ONLY : "audio.m4a"));
            if (video && !audioOnly) {
                o.addProperty("videoUrl", MediaApi.url(r.id(), r.mediaVersion(), "mezz.mp4"));
            }
            if ("audio".equals(r.kind()) && "upload".equals(r.source()) && r.originalWeb()
                    && r.originalFile() != null) {
                o.addProperty("originalUrl", base + "original");
                o.addProperty("originalGainDb", r.originalGainDb() == null ? 0.0 : r.originalGainDb());
                String type = originalType(r.originalFile());
                if (type != null) {
                    o.addProperty("originalType", type);
                }
            }
        }
        return o;
    }

    /**
     * The MIME type (with {@code codecs} where browsers need it to answer) the web client passes
     * to {@code canPlayType} before it plays an original, by the kept file's extension
     * ({@code ingest.Originals#extension}; only the web-playable ones are listed). Null for any
     * other extension: the client then trusts {@code original_web}.
     */
    static String originalType(String originalFile) {
        if (originalFile == null) {
            return null;
        }
        int dot = originalFile.lastIndexOf('.');
        String ext = dot < 0 ? "" : originalFile.substring(dot + 1);
        return switch (ext) {
            case "mp3" -> "audio/mpeg";
            case "flac" -> "audio/flac";
            case "wav" -> "audio/wav";
            case "aac" -> "audio/aac";
            case "m4a" -> "audio/mp4; codecs=\"mp4a.40.2\"";
            case "opus", "ogg" -> "audio/ogg; codecs=\"opus\"";
            case "webm" -> "audio/webm; codecs=\"opus\"";
            default -> null;
        };
    }

    /** {@code ready} (playable), {@code failed} / {@code purged} (never will be) or {@code processing}. */
    static String entryStatus(QueueEntry e) {
        if (e.ready()) {
            return "ready";
        }
        return switch (e.itemStatus()) {
            case "failed", "purged" -> e.itemStatus();
            default -> "processing";
        };
    }

    /** The actor who added an entry, or {@code null} if it is gone. */
    static ActorRef addedBy(Lookup l, String userId, String guestId) {
        if (userId != null) {
            return l.actors().get("u:" + userId);
        }
        return guestId == null ? null : l.actors().get("g:" + guestId);
    }

    static JsonObject actor(ActorRef a) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", a.kind());
        o.addProperty("id", a.id());
        o.addProperty("name", a.name());
        o.addProperty("isGuest", a.isGuest());
        return o;
    }

    /**
     * A queued or suggested entry, without {@code yourVote} (added per socket):
     * {@code entryId, status, item, addedBy?, addedAt, votes, pinned, section}, and {@code audioOnly: true}
     * when it plays audio-only (its {@code item} then as {@link #item(Lookup, String, boolean)}).
     */
    static JsonObject entry(Lookup l, QueueEntry e, RoomSnapshot s) {
        JsonObject o = new JsonObject();
        o.addProperty("entryId", e.id());
        o.addProperty("status", entryStatus(e));
        o.add("item", item(l, e.itemId(), e.audioOnly()));
        if (e.audioOnly()) {
            o.addProperty("audioOnly", true);
        }
        ActorRef by = addedBy(l, e.addedByUserId(), e.addedByGuestId());
        if (by != null) {
            o.add("addedBy", actor(by));
        }
        o.addProperty("addedAt", e.addedAt());
        o.addProperty("votes", s.voteTotal(e.id()));
        o.addProperty("pinned", e.pinned());
        o.addProperty("section", e.section().wire());
        return o;
    }

    /**
     * The current entry: {@code entryId, status, item, addedBy?, addedAt, section}, and {@code audioOnly:
     * true} when it plays audio-only (the mode it started with; {@code item} as
     * {@link #item(Lookup, String, boolean)}).
     */
    static JsonObject current(Lookup l, QueueEntry e) {
        JsonObject o = new JsonObject();
        o.addProperty("entryId", e.id());
        o.addProperty("status", entryStatus(e));
        o.add("item", item(l, e.itemId(), e.audioOnly()));
        if (e.audioOnly()) {
            o.addProperty("audioOnly", true);
        }
        ActorRef by = addedBy(l, e.addedByUserId(), e.addedByGuestId());
        if (by != null) {
            o.add("addedBy", actor(by));
        }
        o.addProperty("addedAt", e.addedAt());
        o.addProperty("section", e.section().wire());
        return o;
    }

    /** The timeline: {@code state, entryId?, anchorServerMs, anchorPositionMs}. */
    static JsonObject timeline(Timeline t) {
        return timeline(t, null);
    }

    /**
     * The timeline with the planned next entry ({@code docs/rooms.md#planned-next}):
     * {@code state, entryId?, anchorServerMs, anchorPositionMs, next?: {entryId, startsAtServerMs, committed}}.
     */
    static JsonObject timeline(Timeline t, PlannedNext next) {
        JsonObject o = new JsonObject();
        o.addProperty("state", t.state().wire());
        if (t.entryId() != null) {
            o.addProperty("entryId", t.entryId());
        }
        o.addProperty("anchorServerMs", t.anchorServerMs());
        o.addProperty("anchorPositionMs", t.anchorPositionMs());
        if (next != null) {
            JsonObject n = new JsonObject();
            n.addProperty("entryId", next.entryId());
            n.addProperty("startsAtServerMs", next.startsAtServerMs());
            n.addProperty("committed", next.committed());
            o.add("next", n);
        }
        return o;
    }

    static JsonObject presence(RoomPresence.Counts c) {
        JsonObject o = new JsonObject();
        o.addProperty("listening", c.listening());
        o.addProperty("remote", c.remote());
        o.addProperty("anonymous", c.anonymous());
        return o;
    }

    /**
     * The presence with the people in the room: the counts plus {@code people: [{actor, mode}]}
     * ({@code mode} {@code listen} or {@code remote}), identified people only, in the order they
     * came; someone whose name can't be found (deleted meanwhile) is left out. A user with a profile
     * picture has {@code avatarUrl} in their actor ({@code avatars}: actor key → URL). Actors only,
     * never an IP address.
     */
    static JsonObject presence(RoomPresence.Counts c, List<RoomPresence.Person> people, Map<String, ActorRef> actors,
                               Map<String, String> avatars) {
        JsonObject o = presence(c);
        JsonArray list = new JsonArray();
        for (RoomPresence.Person p : people) {
            ActorRef a = actors.get(p.actorKey());
            if (a == null) {
                continue;
            }
            JsonObject row = new JsonObject();
            JsonObject actor = actor(a);
            String avatar = avatars.get(p.actorKey());
            if (avatar != null) {
                actor.addProperty("avatarUrl", avatar);
            }
            row.add("actor", actor);
            row.addProperty("mode", p.listening() ? "listen" : "remote");
            list.add(row);
        }
        o.add("people", list);
        return o;
    }

    /** The actors behind these actor keys ({@code u:<id>}, {@code g:<id>}); unknown ones are left out. */
    Map<String, ActorRef> actors(Collection<String> actorKeys) throws SQLException {
        Set<String> userIds = new LinkedHashSet<>();
        Set<String> guestIds = new LinkedHashSet<>();
        for (String key : actorKeys) {
            if (key.startsWith("u:")) {
                userIds.add(key.substring(2));
            } else if (key.startsWith("g:")) {
                guestIds.add(key.substring(2));
            }
        }
        if (userIds.isEmpty() && guestIds.isEmpty()) {
            return Map.of();
        }
        return db.read(c -> {
            Map<String, ActorRef> actors = new HashMap<>();
            names(c, "users", userIds, (id, name) -> actors.put("u:" + id, ActorRef.user(id, name)));
            names(c, "guests", guestIds, (id, name) -> actors.put("g:" + id, ActorRef.guest(id, name)));
            return actors;
        });
    }

    /** The profile picture URLs of the users among these actor keys, by actor key ({@code u:<id>}). */
    Map<String, String> avatars(Collection<String> actorKeys) throws SQLException {
        Set<String> userIds = new LinkedHashSet<>();
        for (String key : actorKeys) {
            if (key.startsWith("u:")) {
                userIds.add(key.substring(2));
            }
        }
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return db.read(c -> {
            Map<String, String> out = new HashMap<>();
            io.siggi.togethertunes.auth.Avatars.urls(c, userIds).forEach((id, url) -> out.put("u:" + id, url));
            return out;
        });
    }

    /** {@code {votes, needed}} for the current entry in {@code vote} mode with vote-skip on, else {@code null}. */
    static JsonObject skipVotes(RoomSnapshot s) {
        if (s.controlMode() != Rooms.ControlMode.VOTE || s.skipVotesNeeded() == null || s.current() == null) {
            return null;
        }
        JsonObject o = new JsonObject();
        o.addProperty("entryId", s.current().id());
        o.addProperty("votes", s.skipVotes());
        o.addProperty("needed", s.skipVotesNeeded());
        return o;
    }

    /**
     * The history: {@code [{entryId, state, item, addedBy?, via?, playedAt}]}, latest first;
     * {@code addedBy}'s name is the one it had when the entry was added, where that was kept.
     */
    static JsonArray history(Lookup l, List<HistoryRow> rows) {
        JsonArray a = new JsonArray();
        for (HistoryRow h : rows) {
            JsonObject o = new JsonObject();
            o.addProperty("entryId", h.entryId());
            o.addProperty("state", h.state());
            o.add("item", item(l, h.itemId()));
            ActorRef by = addedBy(l, h.addedByUserId(), h.addedByGuestId());
            if (by != null && !by.isDeleted() && h.addedByName() != null && !h.addedByName().isEmpty()) {
                by = by.isGuest() ? ActorRef.guest(by.id(), h.addedByName()) : ActorRef.user(by.id(), h.addedByName());
            }
            if (by != null) {
                o.add("addedBy", actor(by));
            }
            if (h.via() != null) {
                o.addProperty("via", h.via());
            }
            o.addProperty("playedAt", h.playedAt());
            a.add(o);
        }
        return a;
    }
}
