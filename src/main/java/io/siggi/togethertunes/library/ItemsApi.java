package io.siggi.togethertunes.library;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.Feature;
import io.siggi.togethertunes.auth.Permission;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Items by id ({@code docs/api.md#items-libraries-playlists-sharing}, {@link Items}). Responses
 * are {@code Cache-Control: no-store}.
 *
 * <ul>
 *   <li>{@code GET /api/items/search?q=&kind=&cursor=&limit=} (signed-in users; {@code 401
 *       not_authenticated} otherwise) → {@code {"items": [{"item", "inYourLibrary"}], "nextCursor"?}}:
 *       every item on the server that isn't purged ({@link ItemSearch}, the Library page's "Search the
 *       whole server"), newest item first. Nothing about whose libraries hold an item. {@code limit}
 *       1..{@value ItemSearch#LIST_MAX}, default {@value ItemSearch#LIST_DEFAULT}; {@code 400
 *       invalid_query} / {@code invalid_kind} / {@code invalid_cursor} / {@code invalid_limit}.</li>
 *   <li>{@code GET /api/search?q=&kind=&type=&sort=&order=&cursor=&limit=&roomId=} → the same shape: every
 *       item on the server that isn't purged, the items in the caller's own library first (then
 *       the rest), each part newest item first; cursor {@code <1|0>_<itemId>}. {@code sort} and
 *       {@code order} as for {@code GET /api/library} ({@link ListSort}; {@code added} is when the
 *       item came to the server; {@code 400 invalid_sort} / {@code invalid_order}). Signed-in users
 *       always; guests and anonymous visitors only with the {@code roomId} (or slug) of a room
 *       where they may request from the library ({@link RoomSearch}: {@code 404 room_not_found},
 *       {@code 403 banned_from_room}, {@code guest_library_requests_disabled},
 *       {@code library_requests_off}); without one {@code 401 not_authenticated}. A user's
 *       {@code roomId} is ignored.</li>
 *   <li>{@code GET /api/items/{id}} (any actor, by direct link) → {@code {"id", "kind", "title",
 *       "artist"?, "album"?, "artists"?, "albumArtist"?, "track"?, "trackTotal"?, "disc"?, "discTotal"?,
 *       "isrc"?, "date"?, "genre"?, "copyright"?, "label"?, "barcode"?, "durationMs"?, "source",
 *       "youtubeId"?, "status", "presentAsAudio", "mediaType", "show"?: {"name", "season"?, "episode"},
 *       "addedAt", "error"?, "mediaVersion", "hasCover", "you": {"inLibrary", "canEdit", "canPurge", "canRetry", "canPin", "canDeleteRecord"}, "pinned"?: {"pinnedAt"},
 *       "undo"?: {"changedAt"}, "links": [{"id", "type", "item"?: {"id", "title", "artist"?, "coverUrl"?, "coverThumbUrl"?,
 *       "status", "mediaType"}, "url"?, "label"?}]}}. The song details ({@link SongDetails}) are left out when empty;
 *       {@code artists} only with two or more names. {@code hasCover}: the current version has a {@code cover.jpg}. {@code error} only for a failed item; {@code undo} only for callers
 *       who may edit the item, while a change can be undone. Nothing about who added the item or whose libraries it is in.
 *       {@code 404 item_not_found}.</li>
 *   <li>{@code PATCH /api/items/{id}} {@code {"title"?, "artist"?, "album"?, "mediaType"?, "show"?}}
 *       plus the song details ({@code "artists"?, "albumArtist"?, "track"?, …}) →
 *       the item page. The adder while it is in their library, or {@code library.editAny}
 *       ({@code 401 not_authenticated} for guests and anonymous callers, {@code 403 forbidden} for
 *       other users). Values are
 *       cleaned like upload metadata (control characters and runs of whitespace become one space,
 *       trimmed); {@code artist}/{@code album} {@code null} or blank clears them. {@code 400
 *       invalid_title} (missing, blank or not a string), {@code invalid_artist},
 *       {@code invalid_album}, {@code invalid_media_type}, {@code invalid_show} ({@code show}:
 *       {@code {"name", "season"?, "episode"}}, name required, numbers whole and ≥ 0),
 *       {@code metadata_too_long} (over {@value UploadMetadata#MAX_CHARS} characters),
 *       {@code unknown_field}, {@code not_a_video} (a type other than {@code audio} on an audio
 *       item), {@code show_required} (type {@code show} without show details), {@code not_a_show}
 *       (show details for another type). Show details are cleared when the type changes away from
 *       {@code show}. {@code presentAsAudio} is derived: a video item of type {@code audio}.
 *       Song details ({@code docs/library-and-ingest.md#song-details}): {@code null} or blank clears
 *       one; {@code artists} (a list of names) sets the list (kept with two or more names) and
 *       {@code artist} to the names joined with ", " (unless {@code artist} is given too; {@code []}
 *       or null clears both), while {@code artist} alone clears the list; track and disc numbers and
 *       totals are whole numbers 1..{@value SongDetails#MAX_NUMBER}; {@code isrc} 12 letters and
 *       digits (stored upper case, hyphens dropped), {@code date} {@code YYYY[-MM[-DD]]},
 *       {@code barcode} 8 to 14 digits. {@code 400 invalid_<field>} in snake case
 *       ({@code invalid_artists}, {@code invalid_album_artist}, {@code invalid_track_total}, …).</li>
 *   <li>{@code PUT /api/items/{id}/links} {@code {"links": [{"type", "itemId"? | "url"?, "label"?}]}} → the
 *       item page: replace the item's linked media ({@link ItemLinks}, {@link Items#setLinks}).
 *       {@code type} {@code music_video} / {@code lyric_video} (with {@code itemId}) or {@code external}
 *       (with an {@code http(s)} {@code url} and an optional {@code label}, ≤ 100 characters). Users
 *       who may edit the item ({@code 401 not_authenticated}, {@code 403 forbidden}); {@code 404
 *       item_not_found} (the item or a target); {@code 400 invalid_link} with {@code reason}
 *       ({@code bad_type}, {@code not_an_item}, {@code bad_url}, {@code bad_label}, {@code self_link},
 *       {@code duplicate}, {@code too_many}, {@code bad_body}) and the link's {@code index};
 *       {@code 400 unknown_field}.</li>
 *   <li>{@code POST /api/items/{id}/undo} (no body) → the item page: go back to the previous media
 *       version ({@code docs/library-and-ingest.md#undo}, {@link Items#undo}). Users who may edit
 *       the item ({@code 401 not_authenticated} for guests and anonymous callers, {@code 403
 *       forbidden} for other users); {@code 404 item_not_found}, {@code 409 nothing_to_undo},
 *       {@code 409 item_busy}.</li>
 *   <li>{@code POST /api/items/{id}/trim} {@code {"videoStartMs", "videoEndMs"?}} and/or
 *       {@code {"audioStartMs", "audioEndMs"?}} → {@code 202}, the item page: trim an item
 *       ({@code docs/library-and-ingest.md#trim}, {@code #audio-trim}, {@link Items#trim}): queues a
 *       {@code trim} job. Times in ms on the original's timeline; an end null or absent (or at/after
 *       the original's end) = to the end; {@code audioStartMs: null} removes the audio trim. The video
 *       trim is for video items only ({@code 409 not_a_video}). Users who may edit the item ({@code 401
 *       not_authenticated}, {@code 403 forbidden}); {@code 404 item_not_found}; {@code 400
 *       invalid_trim} / {@code unknown_field}; {@code 409 not_a_video}, {@code item_not_ready},
 *       {@code no_original}, {@code no_change}, {@code item_busy}. The item page carries the current
 *       trims as {@code trim: {"videoStartMs", "videoEndMs"?, "originalMs", "audioStartMs"?, "audioEndMs"?,
 *       "audioOnlyMs"?, "firstGopFrames"?}} for those who may trim it ({@code firstGopFrames}: a video's
 *       current encode's first GOP, 1..60).</li>
 *   <li>{@code PUT} / {@code DELETE /api/items/{id}/pin} (no body) → the item page: pin or unpin
 *       the item ({@code docs/media-types.md#views-auto-delete-and-pins}, {@link Items#pin}): a
 *       pinned item is never deleted automatically. {@code library.pin} (admins hold every
 *       permission; {@code 401 not_authenticated} for guests and anonymous callers, {@code 403
 *       forbidden} for other users); idempotent; {@code 404 item_not_found}. The item page carries
 *       {@code pinned: {"pinnedAt"}} while pinned (for every caller; not who pinned it) and
 *       {@code you.canPin}. Views ({@code POST /api/items/{id}/view}) are {@link MediaApi}'s.</li>
 *   <li>{@code DELETE /api/items/{id}} → {@code 204}: purge now. {@code library.purge}.
 *       {@code 404 item_not_found}, {@code 409 item_busy} (an ingest job is running). With
 *       {@code retention.purgedEntryDays} 0 the item's library and playlist entries go too.</li>
 *   <li>{@code DELETE /api/admin/items/{id}} → {@code 204}: Delete record ({@link Items#deleteRecord}):
 *       the item row and everything referencing it; audit {@code item.deleted}. Admins only (the
 *       admin role; {@code 401 not_authenticated}, {@code 403 forbidden}). {@code 404
 *       item_not_found}, {@code 409 item_busy}, {@code 409 item_in_room}.</li>
 *   <li>{@code GET /api/items/{id}/job} (any actor) → the latest ingest job {@code {"id", "kind",
 *       "state", "progress", "attempts", "createdAt", "startedAt"?, "finishedAt"?, "log"?}};
 *       {@code log} only for callers who may edit the item. {@code 404 item_not_found},
 *       {@code 404 job_not_found}.</li>
 *   <li>{@code POST /api/items/{id}/retry} → {@code 202 {"itemId", "jobId", "status": "pending"}}:
 *       fetch a failed YouTube item again now ({@link YoutubeImports#retry}). Users who may edit the
 *       item, or hold {@code admin.jobs} ({@code 401 not_authenticated} for guests and anonymous
 *       callers, {@code 403 forbidden} for other users); {@code 403 feature_disabled} while
 *       {@code ytdlp.enabled} is off; and {@link YoutubeImports#retry}'s errors.</li>
 * </ul>
 */
public final class ItemsApi {
    private static final Set<String> FIELDS;

    static {
        Set<String> fields = new java.util.HashSet<>(Set.of("title", "artist", "album", "mediaType", "show"));
        fields.addAll(SongDetails.FIELDS);
        FIELDS = Set.copyOf(fields);
    }

    private final Items items;
    private final Permissions permissions;
    private final YoutubeImports youtube;
    private final ItemSearch search;
    private volatile RoomSearch roomSearch;
    private volatile MetadataLookupApi lookup;
    private volatile CoverUpload coverUpload;
    private volatile VideoSearchApi videoSearch;
    private volatile YoutubeSearchApi youtubeSearch;

    /** Without retries ({@code POST …/retry} answers {@code 404}). */
    public ItemsApi(Items items, Permissions permissions) {
        this(items, permissions, null);
    }

    /** @param youtube retries of failed YouTube items ({@code POST /api/items/{id}/retry}) */
    public ItemsApi(Items items, Permissions permissions, YoutubeImports youtube) {
        this.items = Objects.requireNonNull(items);
        this.permissions = Objects.requireNonNull(permissions);
        this.youtube = youtube;
        this.search = new ItemSearch(items.database());
    }

    public void register(Router router) {
        router.get("/api/items/search", this::search);
        router.get("/api/search", this::searchServer);
        router.get("/api/items/{id}", this::get);
        router.patch("/api/items/{id}", this::update);
        router.delete("/api/items/{id}", this::purge, permissions.hook(Permission.LIBRARY_PURGE));
        router.delete("/api/admin/items/{id}", this::deleteRecord, permissions.adminHook());
        router.get("/api/items/{id}/job", this::job);
        router.post("/api/items/{id}/undo", this::undo);
        router.post("/api/items/{id}/trim", this::trim);
        router.put("/api/items/{id}/links", this::setLinks);
        router.put("/api/items/{id}/pin", this::pin, permissions.hook(Permission.LIBRARY_PIN));
        router.delete("/api/items/{id}/pin", this::unpin, permissions.hook(Permission.LIBRARY_PIN));
        if (youtube != null) {
            router.post("/api/items/{id}/retry", this::retry);
        }
        MetadataLookupApi l = lookup;
        if (l != null) {
            l.register(router);
        }
        if (l != null || coverUpload != null) {
            router.put("/api/items/{id}/cover", this::setCover);
        }
        VideoSearchApi v = videoSearch;
        if (v != null) {
            v.register(router);
        }
        YoutubeSearchApi y = youtubeSearch;
        if (y != null) {
            y.register(router);
        }
    }

    /** The YouTube search ({@code GET /api/youtube/search}). Set before {@link #register}. */
    public void youtubeSearch(YoutubeSearchApi youtubeSearch) {
        this.youtubeSearch = youtubeSearch;
    }

    /** "Find a music video" ({@code POST /api/items/{id}/video-search[/pick]}). Set before {@link #register}. */
    public void videoSearch(VideoSearchApi videoSearch) {
        this.videoSearch = videoSearch;
    }

    /**
     * Replace artwork ({@link CoverUpload}): {@code PUT /api/items/{id}/cover} with an image body.
     * Set before {@link #register}.
     */
    public void coverUpload(CoverUpload coverUpload) {
        this.coverUpload = coverUpload;
    }

    /**
     * {@code PUT /api/items/{id}/cover}: a JSON body {@code {"lookupToken"}} sets a lookup's found
     * cover ({@link MetadataLookupApi}); any other body is an uploaded image ({@link CoverUpload}).
     * Both answer {@code 202} with the item page.
     */
    private void setCover(Request request, Response response) throws Exception {
        String type = request.header("Content-Type");
        boolean json = type != null && type.trim().toLowerCase(java.util.Locale.ROOT).startsWith("application/json");
        MetadataLookupApi l = lookup;
        if (json) {
            if (l == null) {
                throw new HttpError(403, "feature_disabled", "Looking up song details online isn't available on this server");
            }
            l.setCover(request, response);
            return;
        }
        CoverUpload upload = coverUpload;
        if (upload == null) {
            throw HttpError.unsupportedMediaType("Send {\"lookupToken\"} as JSON");
        }
        Actor actor = ActorResolver.actor(request);
        String itemId = request.pathParam("id");
        Items.Rights r = rights(actor);
        upload.replace(actor, itemId, r, request, request.clientIp());
        Items.ItemPage page = items.get(actor, itemId, r);
        response.header("Cache-Control", "no-store");
        response.json(202, page);
    }

    /**
     * Looking details up online ({@link MetadataLookupApi}): its routes are registered with these, and
     * {@code PATCH} then takes {@code lookupToken}. Set before {@link #register}.
     */
    public void lookup(MetadataLookupApi lookup) {
        this.lookup = lookup;
        if (lookup != null) {
            lookup.rights(user -> {
                try {
                    return rights(user);
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    private Items.Rights rights(Actor actor) throws SQLException {
        if (!(actor instanceof Actor.User)) {
            return new Items.Rights(false, false);
        }
        MetadataLookupApi l = lookup;
        return new Items.Rights(permissions.allowed(actor, Permission.LIBRARY_EDIT_ANY),
                permissions.allowed(actor, Permission.LIBRARY_PURGE), permissions.allowed(actor, Permission.ADMIN_JOBS),
                youtube != null && permissions.enabled(Feature.YOUTUBE),
                permissions.allowed(actor, Permission.LIBRARY_PIN), permissions.isAdmin(actor),
                l != null && l.available());
    }

    private void pin(Request request, Response response) throws Exception {
        setPinned(request, response, true);
    }

    private void unpin(Request request, Response response) throws Exception {
        setPinned(request, response, false);
    }

    private void setPinned(Request request, Response response, boolean pinned) throws Exception {
        Actor.User user = (Actor.User) ActorResolver.actor(request); // the permission hook let only users through
        Items.ItemPage page = items.pin(user, request.pathParam("id"), pinned, rights(user), request.clientIp());
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void retry(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        permissions.requireFeature(Feature.YOUTUBE);
        String itemId = request.pathParam("id");
        items.requireRetry(user, itemId, rights(user));
        YoutubeImports.Retried retried = youtube.retry(itemId, user, request.clientIp(), null);
        response.header("Cache-Control", "no-store");
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("itemId", retried.itemId());
        out.put("jobId", retried.jobId());
        out.put("status", retried.status());
        response.json(202, out);
    }

    private void search(Request request, Response response) throws Exception {
        if (!(ActorResolver.actor(request) instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        int limit = limit(request);
        ItemSearch.Page page = search.search(ItemSearch.Scope.server(), user.userId(), request.query("q"),
                emptyToNull(request.query("kind")), emptyToNull(request.query("type")),
                emptyToNull(request.query("cursor")), limit);
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    /**
     * {@code GET /api/search}: the whole-server search, the caller's own library first
     * ({@link ItemSearch#searchMineFirst}). Users search everything (they may play any item);
     * guests and anonymous visitors only from a room ({@code roomId}), where what they find is
     * what they may request there ({@link RoomSearch}); without one, {@code 401}.
     */
    private void searchServer(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        String viewer = null;
        if (actor instanceof Actor.User user) {
            viewer = user.userId();
        } else {
            String room = emptyToNull(request.query("roomId"));
            RoomSearch check = roomSearch;
            if (room == null || check == null) {
                throw new HttpError(401, "not_authenticated", "Log in, or search from a room you are in");
            }
            check.check(actor, room);
        }
        int limit = limit(request);
        ItemSearch.Page page = search.searchMineFirst(viewer, request.query("q"),
                emptyToNull(request.query("kind")), emptyToNull(request.query("type")),
                ListSort.parse(request.query("sort"), request.query("order")), emptyToNull(request.query("cursor")),
                limit);
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private static int limit(Request request) {
        int limit = ItemSearch.LIST_DEFAULT;
        String param = request.query("limit");
        if (param != null && !param.isEmpty()) {
            try {
                limit = Integer.parseInt(param);
            } catch (NumberFormatException e) {
                limit = -1;
            }
            if (limit < 1 || limit > ItemSearch.LIST_MAX) {
                throw new HttpError(400, "invalid_limit", "limit must be 1.." + ItemSearch.LIST_MAX);
            }
        }
        return limit;
    }

    /**
     * Decides whether a guest or anonymous visitor may search from a room: what they may request
     * there ({@code rooms.RequestSearch#requireMayRequest}). Throws an {@link HttpError} to refuse.
     */
    @FunctionalInterface
    public interface RoomSearch {
        void check(Actor actor, String roomIdOrSlug) throws SQLException;
    }

    /** Sets the room check of {@code GET /api/search} for guests and anonymous visitors (none: they get 401). */
    public void roomSearch(RoomSearch roomSearch) {
        this.roomSearch = roomSearch;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private void get(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        Items.ItemPage page = items.get(actor, request.pathParam("id"), rights(actor));
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void job(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        Items.JobView job = items.job(actor, request.pathParam("id"), rights(actor));
        response.header("Cache-Control", "no-store");
        response.json(job);
    }

    private void update(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            // Guests have no library, so they can never edit (like a permission-gated route).
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        JsonObject body = request.readJson(JsonObject.class);
        // lookupToken: the online lookup these details came from; its album object is kept
        JsonObject lookupAlbum = null;
        String itemId = request.pathParam("id");
        if (body != null && body.has("lookupToken")) {
            JsonElement t = body.remove("lookupToken");
            MetadataLookupApi l = lookup;
            if (l == null || !(t instanceof JsonPrimitive p) || !p.isString()) {
                throw new HttpError(400, "invalid_lookup_token", "This lookup has expired; look the details up again");
            }
            lookupAlbum = l.albumFor(user.userId(), itemId, p.getAsString());
        }
        Items.Edit edit = parse(body);
        Items.ItemPage page = items.update(user, itemId, edit, rights(user), request.clientIp());
        if (lookupAlbum != null) {
            items.saveLookup(itemId, lookupAlbum);
        }
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void setLinks(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        List<ItemLinks.NewLink> links = ItemLinks.parse(request.readJson(JsonObject.class));
        Items.ItemPage page = items.setLinks(user, request.pathParam("id"), links, rights(user), request.clientIp());
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void undo(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        Items.ItemPage page = items.undo(user, request.pathParam("id"), rights(user), request.clientIp());
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void trim(Request request, Response response) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        Items.Trim trim = parseTrim(request.readJson(JsonObject.class));
        Items.ItemPage page = items.trim(user, request.pathParam("id"), trim, rights(user), request.clientIp());
        response.header("Cache-Control", "no-store");
        response.json(202, page);
    }

    /**
     * The body of {@code POST /api/items/{id}/trim}: the video trim {@code {"videoStartMs",
     * "videoEndMs"?}}, the audio trim {@code {"audioStartMs", "audioEndMs"?}} ({@code audioStartMs}
     * null: remove it), or both.
     */
    static Items.Trim parseTrim(JsonObject body) {
        if (body == null) {
            throw new HttpError(400, "invalid_trim", "Expected {\"videoStartMs\", \"videoEndMs\"} and/or"
                    + " {\"audioStartMs\", \"audioEndMs\"}");
        }
        for (String key : body.keySet()) {
            if (!key.equals("videoStartMs") && !key.equals("videoEndMs") && !key.equals("audioStartMs")
                    && !key.equals("audioEndMs")) {
                throw new HttpError(400, "unknown_field", "Unknown field: " + key);
            }
        }
        boolean video = body.has("videoStartMs") || body.has("videoEndMs");
        boolean audio = body.has("audioStartMs") || body.has("audioEndMs");
        if (!video && !audio) {
            throw new HttpError(400, "invalid_trim", "Expected videoStartMs or audioStartMs");
        }
        long start = 0;
        Long end = null;
        if (video) {
            Long s = millis(body.get("videoStartMs"));
            if (s == null) {
                throw new HttpError(400, "invalid_trim", "videoStartMs must be a whole number of milliseconds ≥ 0");
            }
            start = s;
            end = end(body, "videoEndMs");
        }
        Long audioStart = null;
        Long audioEnd = null;
        if (audio) {
            JsonElement a = body.get("audioStartMs");
            if (a == null) {
                throw new HttpError(400, "invalid_trim", "audioStartMs must be given with audioEndMs");
            }
            if (!a.isJsonNull()) {
                audioStart = millis(a);
                if (audioStart == null) {
                    throw new HttpError(400, "invalid_trim",
                            "audioStartMs must be a whole number of milliseconds ≥ 0, or null to remove the audio trim");
                }
                audioEnd = end(body, "audioEndMs");
            } else if (body.has("audioEndMs") && !body.get("audioEndMs").isJsonNull()) {
                throw new HttpError(400, "invalid_trim", "audioEndMs needs an audioStartMs");
            }
        }
        return new Items.Trim(video, start, end, audio, audioStart, audioEnd);
    }

    private static Long end(JsonObject body, String key) {
        Long end = millis(body.get(key));
        if (end == null && body.has(key) && !body.get(key).isJsonNull()) {
            throw new HttpError(400, "invalid_trim", key + " must be a whole number of milliseconds, or null");
        }
        return end;
    }

    /** A whole, non-negative number of milliseconds (at most 30 days), or null. */
    private static Long millis(JsonElement e) {
        if (!(e instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        double d = p.getAsDouble();
        if (!Double.isFinite(d) || d < 0 || d > 30L * 24 * 3_600_000 || d != Math.rint(d)) {
            return null;
        }
        return (long) d;
    }

    private void purge(Request request, Response response) throws Exception {
        Actor.User user = (Actor.User) ActorResolver.actor(request); // the permission hook let only users through
        items.purge(request.pathParam("id"), items.auditedBy(user.userId(), request.clientIp()));
        response.empty(204);
    }

    private void deleteRecord(Request request, Response response) throws Exception {
        Actor.User user = (Actor.User) ActorResolver.actor(request); // the admin hook let only admins through
        items.deleteRecord(user, request.pathParam("id"), request.clientIp());
        response.header("Cache-Control", "no-store");
        response.empty(204);
    }

    /** The edit in a PATCH body; see the class comment for the rules. */
    static Items.Edit parse(JsonObject body) {
        if (body == null) {
            return new Items.Edit(null, null, false, null, false);
        }
        for (String key : body.keySet()) {
            if (!FIELDS.contains(key)) {
                throw new HttpError(400, "unknown_field", "Unknown field: " + key);
            }
        }
        String title = null;
        if (body.has("title")) {
            title = text(body.get("title"), "invalid_title");
            if (title == null) {
                throw new HttpError(400, "invalid_title", "The title can't be empty");
            }
        }
        String artist = body.has("artist") ? text(body.get("artist"), "invalid_artist") : null;
        boolean artistGiven = body.has("artist");
        String album = body.has("album") ? text(body.get("album"), "invalid_album") : null;
        Set<String> detailFields = new java.util.HashSet<>();
        SongDetails values = SongDetails.EMPTY;
        if (body.has("artists")) {
            List<String> names = artists(body.get("artists"));
            detailFields.add("artists");
            values = values.with("artists", names);
            if (!artistGiven) {
                artist = SongDetails.joinNames(names);
                if (artist != null && artist.codePointCount(0, artist.length()) > UploadMetadata.MAX_CHARS) {
                    throw new HttpError(400, "metadata_too_long",
                            "The artists' names together take at most " + UploadMetadata.MAX_CHARS + " characters");
                }
                artistGiven = true;
            }
        } else if (artistGiven) {
            detailFields.add("artists"); // a plain artist replaces the list of names
        }
        for (String f : List.of("albumArtist", "genre", "copyright", "label")) {
            if (body.has(f)) {
                detailFields.add(f);
                values = values.with(f, text(body.get(f), code(f)));
            }
        }
        for (String f : List.of("track", "trackTotal", "disc", "discTotal")) {
            if (body.has(f)) {
                detailFields.add(f);
                values = values.with(f, detailNumber(body.get(f), f));
            }
        }
        if (body.has("isrc")) {
            detailFields.add("isrc");
            values = values.with("isrc", checked(body.get("isrc"), "isrc", SongDetails::isrc,
                    "An ISRC has 12 letters and digits, like JPVI02201530"));
        }
        if (body.has("date")) {
            detailFields.add("date");
            values = values.with("date", checked(body.get("date"), "date", SongDetails::date,
                    "The release date must be YYYY, YYYY-MM or YYYY-MM-DD"));
        }
        if (body.has("barcode")) {
            detailFields.add("barcode");
            values = values.with("barcode", checked(body.get("barcode"), "barcode", SongDetails::barcode,
                    "A barcode (UPC/EAN) has 8 to 14 digits"));
        }
        MediaType mediaType = null;
        if (body.has("mediaType")) {
            JsonElement e = body.get("mediaType");
            mediaType = e instanceof JsonPrimitive p && p.isString() ? MediaType.of(p.getAsString()) : null;
            if (mediaType == null) {
                throw new HttpError(400, "invalid_media_type",
                        "mediaType must be audio, uncategorized, music_video, movie, show or video");
            }
        }
        MediaType.Show show = body.has("show") ? show(body.get("show")) : null;
        return new Items.Edit(title, artist, artistGiven && artist == null, album,
                body.has("album") && album == null, mediaType, show,
                detailFields.isEmpty() ? null : new SongDetails.Patch(detailFields, values));
    }

    /** {@code invalid_<field>} in snake case ({@code trackTotal} → {@code invalid_track_total}). */
    static String code(String field) {
        return "invalid_" + field.replaceAll("([A-Z])", "_$1").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * {@code artists}: a list of names (strings), cleaned, blanks and repeats dropped; null or
     * {@code []} for none. {@code 400 invalid_artists} (not a list of strings, more than
     * {@value SongDetails#MAX_ARTISTS} names), {@code metadata_too_long} (a name over
     * {@value UploadMetadata#MAX_CHARS} characters).
     */
    static List<String> artists(JsonElement e) {
        if (e == null || e.isJsonNull()) {
            return List.of();
        }
        if (!e.isJsonArray()) {
            throw new HttpError(400, "invalid_artists", "artists must be a list of names");
        }
        java.util.ArrayList<String> raw = new java.util.ArrayList<>();
        for (JsonElement n : e.getAsJsonArray()) {
            if (!(n instanceof JsonPrimitive p) || !p.isString()) {
                throw new HttpError(400, "invalid_artists", "Each artist must be a name (a string)");
            }
            String name = p.getAsString();
            if (name.codePointCount(0, name.length()) > UploadMetadata.MAX_CHARS) {
                throw new HttpError(400, "metadata_too_long", "At most " + UploadMetadata.MAX_CHARS + " characters");
            }
            raw.add(name);
        }
        List<String> names = SongDetails.cleanNames(raw);
        if (names.size() > SongDetails.MAX_ARTISTS) {
            throw new HttpError(400, "invalid_artists", "At most " + SongDetails.MAX_ARTISTS + " artists");
        }
        return names;
    }

    /** A track or disc number or total: whole, 1..{@value SongDetails#MAX_NUMBER}; null clears. */
    private static Integer detailNumber(JsonElement e, String field) {
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (e instanceof JsonPrimitive p && p.isNumber()) {
            double d = p.getAsDouble();
            if (Double.isFinite(d) && d >= 1 && d <= SongDetails.MAX_NUMBER && d == Math.rint(d)) {
                return (int) d;
            }
        }
        throw new HttpError(400, code(field), field + " must be a whole number from 1 to " + SongDetails.MAX_NUMBER
                + ", or null");
    }

    /** A string field with a format: null or blank clears; else {@code check} must accept it. */
    private static String checked(JsonElement e, String field, java.util.function.UnaryOperator<String> check,
                                  String message) {
        String value = text(e, code(field));
        if (value == null) {
            return null;
        }
        String ok = check.apply(value);
        if (ok == null) {
            throw new HttpError(400, code(field), message);
        }
        return ok;
    }

    /**
     * A show's details: {@code {"name", "season"?, "episode"}} (name required, numbers whole and
     * ≥ 0; season null or absent for none). {@code 400 invalid_show} otherwise.
     */
    static MediaType.Show show(JsonElement e) {
        if (!(e instanceof JsonObject o)) {
            throw new HttpError(400, "invalid_show", "show must be {name, season?, episode}");
        }
        for (String key : o.keySet()) {
            if (!key.equals("name") && !key.equals("season") && !key.equals("episode")) {
                throw new HttpError(400, "unknown_field", "Unknown field: show." + key);
            }
        }
        String name = text(o.get("name"), "invalid_show");
        if (name == null) {
            throw new HttpError(400, "invalid_show", "A show episode needs the show's name");
        }
        Integer season = null;
        JsonElement s = o.get("season");
        if (s != null && !s.isJsonNull()) {
            season = number(s);
            if (season == null) {
                throw new HttpError(400, "invalid_show", "The season must be a whole number ≥ 0, or null");
            }
        }
        Integer episode = number(o.get("episode"));
        if (episode == null) {
            throw new HttpError(400, "invalid_show", "The episode must be a whole number ≥ 0");
        }
        return new MediaType.Show(name, season, episode);
    }

    /** A whole number 0..{@link MediaType.Show#MAX_NUMBER}, or null. */
    private static Integer number(JsonElement e) {
        if (!(e instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        double d = p.getAsDouble();
        if (!Double.isFinite(d) || d < 0 || d > MediaType.Show.MAX_NUMBER || d != Math.rint(d)) {
            return null;
        }
        return (int) d;
    }

    /** A cleaned string, or null for JSON null / blank. */
    private static String text(JsonElement e, String code) {
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (!(e instanceof JsonPrimitive p) || !p.isString()) {
            throw new HttpError(400, code, "Must be a string");
        }
        String raw = p.getAsString();
        if (raw.codePointCount(0, raw.length()) > UploadMetadata.MAX_CHARS) {
            throw new HttpError(400, "metadata_too_long", "At most " + UploadMetadata.MAX_CHARS + " characters");
        }
        return UploadMetadata.clean(raw);
    }
}
