package io.siggi.togethertunes.rooms;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The alone state and the user's own play history over HTTP ({@link AloneSessions},
 * {@link PlayHistory}; {@code docs/api.md#alone-state}). Users only: guests and anonymous callers
 * get {@code 401 not_authenticated}. Responses are {@code Cache-Control: no-store}.
 *
 * <ul>
 *   <li>{@code GET /api/me/play-session} → the session {@code {"aloneRoomId", "roomId"?, "deletedRoom"?:
 *       {"name"}}}: the user's alone room (made on first use; play it through the room socket like
 *       any room), the room they are in (absent: alone), and a room deleted while they were in it
 *       (they still choose fork or restore).</li>
 *   <li>{@code POST /api/me/play-session/join} {@code {"room": idOrSlug}} → the session. Saves the alone
 *       state (pauses it) when coming from it. {@code 404 room_not_found} / {@code 403
 *       banned_from_room}, {@code 409 alone_room}.</li>
 *   <li>{@code POST /api/me/play-session/leave} {@code {"choice": "fork"|"restore"}} → the session (now
 *       alone). {@code 400 invalid_choice}, {@code 409 not_in_room}.</li>
 *   <li>{@code GET /api/me/history?cursor=&limit=} → {@code {"items": [{"id", "playedAt", "item",
 *       "room"?: {"id"?, "name"}}], "nextCursor"?}}, newest first; {@code room} absent: it played
 *       alone; {@code room.id} absent: that room was deleted since. {@code limit}
 *       1..{@value PlayHistory#LIST_MAX}, default {@value PlayHistory#LIST_DEFAULT}; {@code 400
 *       invalid_cursor} / {@code invalid_limit}. Each item also has {@code "source"}: {@code room},
 *       {@code alone}, {@code offline} or {@code app}.</li>
 *   <li>{@code POST /api/me/plays} {@code {"plays": [{"id", "itemId", "playedAt", "playedMs",
 *       "source"}]}} → {@code {"accepted", "ignored"}}: plays an app made itself ({@link
 *       PlayHistory#report}). At most {@value PlayHistory#REPORT_MAX} plays ({@code 413
 *       too_many_plays}); a malformed body or play ({@code id} not a UUIDv7, {@code playedAt} or
 *       {@code playedMs} not a whole number, {@code playedMs} negative, {@code source} not
 *       {@code offline}/{@code app}) is {@code 400 invalid_plays} and records nothing. Unknown
 *       fields inside a play are ignored (a newer app's extra fields don't block its queue).</li>
 * </ul>
 */
final class AloneApi {
    private static final Set<String> JOIN_FIELDS = Set.of("room");
    private static final Set<String> LEAVE_FIELDS = Set.of("choice");
    private static final Set<String> PLAYS_FIELDS = Set.of("plays");

    private final AloneSessions sessions;
    private final PlayHistory history;

    AloneApi(AloneSessions sessions, PlayHistory history) {
        this.sessions = Objects.requireNonNull(sessions);
        this.history = Objects.requireNonNull(history);
    }

    void register(Router router) {
        router.get("/api/me/play-session", this::get);
        router.post("/api/me/play-session/join", this::join);
        router.post("/api/me/play-session/leave", this::leave);
        router.get("/api/me/history", this::history);
        router.post("/api/me/plays", this::plays);
    }

    private static Actor.User user(Request request) throws Exception {
        if (ActorResolver.actor(request) instanceof Actor.User user) {
            return user;
        }
        throw new HttpError(401, "not_authenticated", "Log in first");
    }

    private void get(Request request, Response response) throws Exception {
        AloneSessions.Session s = sessions.get(user(request));
        response.header("Cache-Control", "no-store");
        response.json(s);
    }

    private void join(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        JsonObject body = request.readJson(JsonObject.class);
        RoomsApi.fields(body, JOIN_FIELDS);
        String room = RoomsApi.string(body.get("room"), "invalid_room");
        if (room == null) {
            throw new HttpError(400, "invalid_room", "room (an id or link name) is required");
        }
        AloneSessions.Session s = sessions.join(user, room);
        response.header("Cache-Control", "no-store");
        response.json(s);
    }

    private void leave(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        JsonObject body = request.readJson(JsonObject.class);
        RoomsApi.fields(body, LEAVE_FIELDS);
        AloneSessions.Choice choice = AloneSessions.Choice.parse(RoomsApi.string(body.get("choice"), "invalid_choice"));
        if (choice == null) {
            throw new HttpError(400, "invalid_choice", "choice must be fork or restore");
        }
        AloneSessions.Session s = sessions.leave(user, choice);
        response.header("Cache-Control", "no-store");
        response.json(s);
    }

    private void history(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        String param = request.query("limit");
        int limit = PlayHistory.LIST_DEFAULT;
        if (param != null && !param.isEmpty()) {
            try {
                limit = Integer.parseInt(param);
            } catch (NumberFormatException e) {
                limit = -1;
            }
            if (limit < 1 || limit > PlayHistory.LIST_MAX) {
                throw new HttpError(400, "invalid_limit", "limit must be 1.." + PlayHistory.LIST_MAX);
            }
        }
        String cursor = request.query("cursor");
        PlayHistory.Page page = history.list(user.userId(), cursor == null || cursor.isEmpty() ? null : cursor, limit);
        response.header("Cache-Control", "no-store");
        response.json(page);
    }

    private void plays(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        JsonObject body = request.readJson(JsonObject.class);
        RoomsApi.fields(body, PLAYS_FIELDS);
        if (!(body.get("plays") instanceof JsonArray array)) {
            throw invalidPlays("plays must be an array");
        }
        if (array.size() > PlayHistory.REPORT_MAX) {
            throw new HttpError(413, "too_many_plays", "At most " + PlayHistory.REPORT_MAX + " plays per request");
        }
        List<PlayHistory.Play> plays = new ArrayList<>(array.size());
        for (JsonElement e : array) {
            if (!(e instanceof JsonObject o)) {
                throw invalidPlays("Each play must be an object");
            }
            String id = text(o.get("id"));
            if (id == null || !UuidV7.isValid(id)) {
                throw invalidPlays("id must be a UUIDv7");
            }
            String itemId = text(o.get("itemId"));
            if (itemId == null) {
                throw invalidPlays("itemId is required");
            }
            Long playedAt = whole(o.get("playedAt"));
            if (playedAt == null) {
                throw invalidPlays("playedAt must be epoch milliseconds");
            }
            Long playedMs = whole(o.get("playedMs"));
            if (playedMs == null || playedMs < 0) {
                throw invalidPlays("playedMs must be a whole number, 0 or more");
            }
            String source = text(o.get("source"));
            if (source == null || !PlayHistory.REPORTED_SOURCES.contains(source)) {
                throw invalidPlays("source must be offline or app");
            }
            plays.add(new PlayHistory.Play(id, itemId, playedAt, playedMs, source));
        }
        PlayHistory.Reported r = history.report(user.userId(), plays);
        response.header("Cache-Control", "no-store");
        response.json(r);
    }

    private static HttpError invalidPlays(String message) {
        return new HttpError(400, "invalid_plays", message);
    }

    private static String text(JsonElement e) {
        return e instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
    }

    /** A JSON number that is a whole number fitting a long, else {@code null}. */
    private static Long whole(JsonElement e) {
        if (!(e instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        try {
            return new BigDecimal(p.getAsString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            return null;
        }
    }
}
