package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.simplewebsocket.SimpleWebsocket;
import io.siggi.simplewebsocket.WebSocketConnector;
import io.siggi.simplewebsocket.WebSocketMessage;
import io.siggi.simplewebsocket.WebsocketHeaders;
import io.siggi.togethertunes.auth.Accounts;
import io.siggi.togethertunes.auth.Invites;
import io.siggi.togethertunes.auth.InvitesApi;
import io.siggi.togethertunes.auth.UserSettings;
import io.siggi.togethertunes.auth.UserSettingsApi;
import io.siggi.togethertunes.auth.ActorResolver;
import io.siggi.togethertunes.auth.AdminActivityApi;
import io.siggi.togethertunes.auth.AdminApi;
import io.siggi.togethertunes.auth.AuthApi;
import io.siggi.togethertunes.auth.AuthRateLimits;
import io.siggi.togethertunes.auth.BuiltinRoles;
import io.siggi.togethertunes.auth.Guests;
import io.siggi.togethertunes.auth.Identities;
import io.siggi.togethertunes.auth.IdentityTickets;
import io.siggi.togethertunes.auth.MeApi;
import io.siggi.togethertunes.auth.Passwords;
import io.siggi.togethertunes.auth.Permissions;
import io.siggi.togethertunes.auth.Providers;
import io.siggi.togethertunes.auth.Roles;
import io.siggi.togethertunes.auth.Sessions;
import io.siggi.togethertunes.auth.SessionsApi;
import io.siggi.togethertunes.auth.SetupApi;
import io.siggi.togethertunes.auth.Users;
import io.siggi.togethertunes.config.Config;
import io.siggi.togethertunes.config.ConfigLoader;
import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.MigrationRunner;
import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.RateLimiter;
import io.siggi.togethertunes.http.Router;
import io.siggi.togethertunes.http.StaticFiles;
import io.siggi.togethertunes.http.WebServer;
import io.siggi.togethertunes.secrets.SecretCipher;
import io.siggi.togethertunes.settings.Settings;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The permission matrix ({@code docs/milestones.md}, M1 security): every route of
 * {@link Main#router} is called by each kind of actor, and the status must be exactly the one in
 * the {@link #MATRIX} table.
 *
 * <ul>
 *   <li><b>Columns</b>: {@link Who#ANONYMOUS}, {@link Who#GUEST} (a guest identity, run once in
 *       cookie mode and once in IP mode), {@link Who#USER} (a fresh account with the default
 *       {@code user} role) and {@link Who#ADMIN} (a fresh account holding the built-in
 *       {@code admin} role).</li>
 *   <li><b>Fresh state per cell</b>: each call gets a new caller and, where the route needs one,
 *       a new target (a user, a role, a spare session of the caller), so destructive calls (logout,
 *       password change, revoking sessions, deleting a role) can't affect other cells.</li>
 *   <li><b>Completeness</b>: the rows must name exactly the routes the router has, so a new route
 *       fails this test until its row is added. Later milestones extend the table with their
 *       routes (and, for room-scoped routes, room-role columns as they become relevant).</li>
 *   <li><b>Denials</b>: every {@code 401} must be {@code not_authenticated} and every {@code 403}
 *       must carry an error code, so a refusal can't be mistaken for an unrelated client error.</li>
 * </ul>
 *
 * <p>Requests send a valid body for the caller, so an allowed cell shows the route's real success
 * status rather than a validation error that would hide a missing permission check.
 */
class PermissionMatrixTest {
    private static final String PUBLIC_BASE_URL = "https://tunes.example";
    private static final int WS_UPGRADED = 101;

    /** The kinds of caller, in table column order. */
    enum Who { ANONYMOUS, GUEST, USER, ADMIN }

    /**
     * What a cell sends. {@code body} may be null. {@code websocket}: open a socket instead.
     * {@code headers}: extra request headers.
     */
    record Call(String method, String path, String body, boolean websocket, Map<String, String> headers) {
        Call(String method, String path, String body, boolean websocket) {
            this(method, path, body, websocket, Map.of());
        }

        static Call get(String path) {
            return new Call("GET", path, null, false);
        }

        static Call delete(String path) {
            return new Call("DELETE", path, null, false);
        }

        static Call post(String path, String body) {
            return new Call("POST", path, body, false);
        }

        static Call patch(String path, String body) {
            return new Call("PATCH", path, body, false);
        }

        static Call put(String path, String body) {
            return new Call("PUT", path, body, false);
        }

        static Call socket(String path) {
            return new Call("GET", path, null, true);
        }

        Call withBody(String json) {
            return new Call(method, path, json, websocket, headers);
        }

        Call withHeader(String name, String value) {
            Map<String, String> h = new LinkedHashMap<>(headers);
            h.put(name, value);
            return new Call(method, path, body, websocket, Map.copyOf(h));
        }
    }

    /**
     * One route: how to call it in a cell, and the expected status for anonymous / guest / user /
     * admin.
     */
    record Row(String route, Function<Cell, Call> call, int anonymous, int guest, int user, int admin) {
        int expected(Who who) {
            return switch (who) {
                case ANONYMOUS -> anonymous;
                case GUEST -> guest;
                case USER -> user;
                case ADMIN -> admin;
            };
        }
    }

    private static Row row(String route, Function<Cell, Call> call, int anonymous, int guest, int user, int admin) {
        return new Row(route, call, anonymous, guest, user, admin);
    }

    /** An admin route: 401 for anonymous and guests, 403 for a plain user, {@code ok} for an admin. */
    private static Row admin(String route, Function<Cell, Call> call, int ok) {
        return row(route, call, 401, 401, 403, ok);
    }

    // ------------------------------------------------------------------ the table

    /** A valid app authorization request (docs/auth.md#app-login), as a query and as the consent page's body. */
    private static final String APP_QUERY = "response_type=code&client_id=togethertunes-app"
            + "&redirect_uri=http%3A%2F%2F127.0.0.1%3A5000%2Fcallback&code_challenge=" + "c".repeat(43)
            + "&code_challenge_method=S256&state=s&device_name=Phone";
    private static final String APP_AUTHORIZE_JSON = "{\"response_type\":\"code\",\"client_id\":\"togethertunes-app\","
            + "\"redirect_uri\":\"http://127.0.0.1:5000/callback\",\"code_challenge\":\"" + "c".repeat(43) + "\","
            + "\"code_challenge_method\":\"S256\",\"state\":\"s\",\"device_name\":\"Phone\",\"decision\":\"allow\"}";

    /** Every route, as {@code "METHOD pattern"} (see {@link Router#routes()}). Extend per milestone. */
    private static final List<Row> MATRIX = List.of(
            // Setup: done once the first account exists, whoever asks.
            row("GET /api/setup", c -> Call.get("/api/setup"), 200, 200, 200, 200),
            row("POST /api/setup", c -> Call.post("/api/setup", c.newAccountJson()), 409, 409, 409, 409),

            // Auth: open to every caller (registration is open in this fixture).
            row("POST /api/auth/register", c -> Call.post("/api/auth/register", c.newAccountJson()), 201, 201, 201, 201),
            row("POST /api/auth/login", c -> Call.post("/api/auth/login", c.targetCredentialsJson()), 200, 200, 200, 200),
            row("POST /api/auth/logout", c -> Call.post("/api/auth/logout", null), 204, 204, 204, 204),
            row("POST /api/auth/token", c -> Call.post("/api/auth/token", c.targetCredentialsJson()), 201, 201, 201, 201),
            row("GET /api/auth/providers", c -> Call.get("/api/auth/providers"), 200, 200, 200, 200),
            // App login (AppLoginApi): server info and the check for anyone; only a user's cookie
            // session authorizes; the token endpoint is open (an unknown code here).
            row("GET /api/server-info", c -> Call.get("/api/server-info"), 200, 200, 200, 200),
            row("GET /api/oauth/authorize-check", c -> Call.get("/api/oauth/authorize-check?" + APP_QUERY),
                    200, 200, 200, 200),
            row("POST /api/oauth/authorize", c -> Call.post("/api/oauth/authorize", APP_AUTHORIZE_JSON),
                    401, 401, 200, 200),
            row("POST /api/oauth/token", c -> Call.post("/api/oauth/token", "{\"grant_type\":\"authorization_code\","
                    + "\"code\":\"nope\",\"redirect_uri\":\"http://127.0.0.1:5000/callback\","
                    + "\"client_id\":\"togethertunes-app\",\"code_verifier\":\"" + "v".repeat(43) + "\"}"),
                    400, 400, 400, 400),
            // Device code (RFC 8628): the app's request is open; the /link page's lookup and Allow/Deny
            // are a user's cookie session only (an unknown code here: 404 past the permission check).
            row("POST /api/oauth/device", c -> Call.post("/api/oauth/device", "{\"client_id\":\"togethertunes-app\","
                    + "\"device_name\":\"TV\"}"), 200, 200, 200, 200),
            row("POST /api/oauth/device/lookup", c -> Call.post("/api/oauth/device/lookup",
                    "{\"user_code\":\"BCDF-GHJK\"}"), 401, 401, 404, 404),
            row("POST /api/oauth/device/approve", c -> Call.post("/api/oauth/device/approve",
                    "{\"user_code\":\"BCDF-GHJK\",\"decision\":\"allow\"}"), 401, 401, 404, 404),
            // Provider login (OidcLogin): always a redirect, to the provider or back with an error
            // (here: no such provider, or no such state).
            row("GET /auth/oidc/{slug}/start", c -> Call.get("/auth/oidc/nope/start"), 302, 302, 302, 302),
            row("GET /auth/oidc/{slug}/callback", c -> Call.get("/auth/oidc/nope/callback?state=x&code=y"),
                    302, 302, 302, 302),
            // The page a popup login ends at: a static page for every caller.
            row("GET /auth/popup-done", c -> Call.get("/auth/popup-done"), 200, 200, 200, 200),

            // Me: users and guests manage themselves; an anonymous caller only reads.
            row("GET /api/me", c -> Call.get("/api/me"), 200, 200, 200, 200),
            row("PATCH /api/me", c -> Call.patch("/api/me", c.selfRenameJson()), 401, 200, 200, 200),
            // Deleting one's own account (confirmed with the password): users only.
            row("DELETE /api/me", c -> Call.delete("/api/me").withBody("{\"password\":\"" + c.password + "\"}"),
                    401, 401, 204, 204),
            row("POST /api/me/password", c -> Call.post("/api/me/password", c.passwordChangeJson()), 401, 401, 204, 204),
            row("POST /api/me/guest", c -> Call.post("/api/me/guest", null), 201, 200, 409, 409),
            row("PATCH /api/me/guest", c -> Call.patch("/api/me/guest", c.guestRenameJson()), 401, 200, 409, 409),
            row("GET /api/me/sessions", c -> Call.get("/api/me/sessions"), 401, 401, 200, 200),
            row("DELETE /api/me/sessions", c -> Call.delete("/api/me/sessions"), 401, 401, 200, 200),
            row("DELETE /api/me/sessions/{id}", c -> Call.delete("/api/me/sessions/" + c.spareSessionId()),
                    401, 401, 204, 204),
            // Import tokens (docs/auth.md#import-tokens): users only.
            row("GET /api/me/import-tokens", c -> Call.get("/api/me/import-tokens"), 401, 401, 200, 200),
            row("POST /api/me/import-tokens", c -> Call.post("/api/me/import-tokens", "{\"name\":\"Phone\"}"),
                    401, 401, 201, 201),
            row("DELETE /api/me/import-tokens/{id}", c -> Call.delete("/api/me/import-tokens/" + c.spareImportTokenId()),
                    401, 401, 204, 204),
            // Preferences (UserSettingsApi): users only.
            row("GET /api/me/settings", c -> Call.get("/api/me/settings"), 401, 401, 200, 200),
            row("PATCH /api/me/settings", c -> Call.patch("/api/me/settings", "{\"doubleClickAlone\":\"queue\"}"),
                    401, 401, 200, 200),
            // Device names (UserDevicesApi, "Play on several devices"): users only.
            row("PUT /api/me/devices/{deviceId}", c -> Call.put("/api/me/devices/matrix-device-1", "{\"name\":\"Phone\"}"),
                    401, 401, 200, 200),
            // Profile pictures (AvatarsApi): users only; "hello" isn't a PNG. Anyone may load a picture
            // (none set here: 404).
            row("PUT /api/me/avatar", c -> Call.put("/api/me/avatar", "hello"), 401, 401, 422, 422),
            row("DELETE /api/me/avatar", c -> Call.delete("/api/me/avatar"), 401, 401, 204, 204),
            row("GET /avatars/{file}", c -> Call.get("/avatars/" + c.targetUserId() + ".jpg"), 404, 404, 404, 404),
            row("GET /api/me/identities", c -> Call.get("/api/me/identities"), 401, 401, 200, 200),
            row("DELETE /api/me/identities/{id}", c -> Call.delete("/api/me/identities/" + c.spareIdentityId()),
                    401, 401, 204, 204),
            // Guest -> account merge (GuestMerge): users only; the cells hold no gid cookie next to
            // their sid, so a user has nothing to merge (GuestMergeApiTest covers the merge itself).
            row("GET /api/me/merge-guest", c -> Call.get("/api/me/merge-guest"), 401, 401, 200, 200),
            row("POST /api/me/merge-guest", c -> Call.post("/api/me/merge-guest", null), 401, 401, 404, 404),

            // Invites (InvitesApi): users.invite (admins hold it), admin.users sees all.
            row("POST /api/invites", c -> Call.post("/api/invites", null), 401, 401, 403, 201),
            row("GET /api/invites", c -> Call.get("/api/invites"), 401, 401, 403, 200),
            row("DELETE /api/invites/{id}", c -> Call.delete("/api/invites/nope"), 401, 401, 403, 404),

            // Admin: admin.users / admin.roles / admin.settings / ip.view.
            admin("GET /api/admin/users", c -> Call.get("/api/admin/users"), 200),
            admin("POST /api/admin/users", c -> Call.post("/api/admin/users", c.newAccountJson()), 201),
            admin("GET /api/admin/users/{id}", c -> Call.get("/api/admin/users/" + c.targetUserId()), 200),
            admin("PATCH /api/admin/users/{id}", c -> Call.patch("/api/admin/users/" + c.targetUserId(),
                    "{\"displayName\":\"Renamed\"}"), 200),
            admin("DELETE /api/admin/users/{id}", c -> Call.delete("/api/admin/users/" + c.targetUserId()), 204),
            // Purge: the target is a live account, so the admin gets 409 not_deleted (past the permission check).
            admin("POST /api/admin/users/{id}/purge", c -> Call.post("/api/admin/users/" + c.targetUserId()
                    + "/purge", null), 409),
            admin("POST /api/admin/users/{id}/password", c -> Call.post("/api/admin/users/" + c.targetUserId()
                    + "/password", "{\"password\":\"temporary-password\"}"), 204),
            // No PNG: the admin reaches the image check (the same as PUT /api/me/avatar).
            admin("PUT /api/admin/users/{id}/avatar", c -> Call.put("/api/admin/users/" + c.targetUserId()
                    + "/avatar", "hello"), 422),
            admin("DELETE /api/admin/users/{id}/avatar", c -> Call.delete("/api/admin/users/" + c.targetUserId()
                    + "/avatar"), 204),
            admin("GET /api/admin/users/{id}/roles", c -> Call.get("/api/admin/users/" + c.targetUserId() + "/roles"), 200),
            admin("PUT /api/admin/users/{id}/roles", c -> Call.put("/api/admin/users/" + c.targetUserId() + "/roles",
                    "{\"roleIds\":[\"" + c.targetRoleId() + "\"]}"), 200),
            // Library import (admin.users): a check of an empty export works; the target has no import to start.
            admin("GET /api/admin/users/{id}/library-import",
                    c -> Call.get("/api/admin/users/" + c.targetUserId() + "/library-import"), 200),
            admin("POST /api/admin/users/{id}/library-import", c -> Call.post("/api/admin/users/" + c.targetUserId()
                    + "/library-import", c.importSourceJson()), 201),
            admin("POST /api/admin/users/{id}/library-import/start",
                    c -> Call.post("/api/admin/users/" + c.targetUserId() + "/library-import/start", null), 404),
            admin("POST /api/admin/users/{id}/library-import/cancel",
                    c -> Call.post("/api/admin/users/" + c.targetUserId() + "/library-import/cancel", null), 404),
            admin("GET /api/admin/users/{id}/library-import/problems",
                    c -> Call.get("/api/admin/users/" + c.targetUserId() + "/library-import/problems"), 404),
            admin("POST /api/admin/library-import/uploads", c -> Call.post("/api/admin/library-import/uploads",
                    "{\"filename\":\"export.zip\",\"size\":5}"), 201),
            admin("GET /api/admin/library-import/uploads/{uploadId}",
                    c -> Call.get("/api/admin/library-import/uploads/" + c.importUploadId()), 200),
            admin("PUT /api/admin/library-import/uploads/{uploadId}/chunks/{n}",
                    c -> Call.put("/api/admin/library-import/uploads/" + c.importUploadId() + "/chunks/0", "hello"), 200),
            // all bytes not there yet: the route's own refusal, after the permission check
            admin("POST /api/admin/library-import/uploads/{uploadId}/complete",
                    c -> Call.post("/api/admin/library-import/uploads/" + c.importUploadId() + "/complete", null), 409),
            admin("DELETE /api/admin/library-import/uploads/{uploadId}",
                    c -> Call.delete("/api/admin/library-import/uploads/" + c.importUploadId()), 204),
            admin("GET /api/admin/roles", c -> Call.get("/api/admin/roles"), 200),
            admin("POST /api/admin/roles", c -> Call.post("/api/admin/roles",
                    "{\"name\":\"role " + c.n + "\",\"permissions\":[\"rooms.create\"]}"), 201),
            admin("GET /api/admin/roles/{id}", c -> Call.get("/api/admin/roles/" + c.targetRoleId()), 200),
            admin("PATCH /api/admin/roles/{id}", c -> Call.patch("/api/admin/roles/" + c.targetRoleId(),
                    "{\"name\":\"renamed " + c.n + "\"}"), 200),
            admin("DELETE /api/admin/roles/{id}", c -> Call.delete("/api/admin/roles/" + c.targetRoleId()), 204),
            admin("GET /api/admin/roles/{id}/permissions",
                    c -> Call.get("/api/admin/roles/" + c.targetRoleId() + "/permissions"), 200),
            admin("PUT /api/admin/roles/{id}/permissions", c -> Call.put("/api/admin/roles/" + c.targetRoleId()
                    + "/permissions", "{\"permissions\":[\"library.upload\"]}"), 200),
            admin("GET /api/admin/providers", c -> Call.get("/api/admin/providers"), 200),
            admin("POST /api/admin/providers", c -> Call.post("/api/admin/providers", c.newProviderJson()), 201),
            admin("GET /api/admin/providers/{id}", c -> Call.get("/api/admin/providers/" + c.targetProviderId()), 200),
            admin("PATCH /api/admin/providers/{id}", c -> Call.patch("/api/admin/providers/" + c.targetProviderId(),
                    "{\"displayName\":\"Renamed\",\"clientSecret\":\"new-secret\"}"), 200),
            admin("DELETE /api/admin/providers/{id}", c -> Call.delete("/api/admin/providers/" + c.targetProviderId()), 204),
            admin("GET /api/admin/settings", c -> Call.get("/api/admin/settings"), 200),
            admin("PATCH /api/admin/settings", c -> Call.patch("/api/admin/settings", "{\"overlay.enabled\":false}"), 200),
            admin("GET /api/admin/storage", c -> Call.get("/api/admin/storage"), 200),
            admin("GET /api/admin/encoding", c -> Call.get("/api/admin/encoding"), 200),
            admin("GET /api/admin/guests", c -> Call.get("/api/admin/guests"), 200),
            admin("GET /api/admin/audit", c -> Call.get("/api/admin/audit"), 200),
            admin("GET /api/admin/ip/sessions/{userId}", c -> Call.get("/api/admin/ip/sessions/" + c.targetUserId()), 200),

            // Uploads: library.upload (the default user role has it). Guests upload only as a request
            // in a room (no roomId here → 401), and with guests.canUpload off (the default) the
            // routes of an upload in progress refuse them with 403 guest_uploads_disabled
            // (GuestUploadsContract covers the guest path). complete is sent before any chunk, so an
            // allowed caller gets 409 upload_incomplete (UploadsContract covers a full complete).
            row("POST /api/uploads", c -> Call.post("/api/uploads", "{\"filename\":\"song.mp3\",\"size\":10}"),
                    401, 401, 201, 201),
            row("PUT /api/uploads/{id}", c -> Call.put("/api/uploads/" + c.uploadId(), "hello")
                    .withHeader("Content-Range", "bytes 0-4/10"), 401, 403, 200, 200),
            row("GET /api/uploads/{id}", c -> Call.get("/api/uploads/" + c.uploadId()), 401, 403, 200, 200),
            row("POST /api/uploads/{id}/complete", c -> Call.post("/api/uploads/" + c.uploadId() + "/complete", null),
                    401, 403, 409, 409),

            // YouTube imports: library.youtube (default user role), gated by ytdlp.enabled. Guests'
            // YouTube links are room requests (M3). A link that isn't a YouTube video gets an
            // allowed caller 400 without running yt-dlp (YoutubeImportsContract covers the rest).
            row("POST /api/imports/youtube", c -> Call.post("/api/imports/youtube", "{\"url\":\"https://example.com/\"}"),
                    401, 401, 400, 400),

            // The caller's own library: users only (guests have no library).
            row("GET /api/library", c -> Call.get("/api/library?q=song&kind=audio"), 401, 401, 200, 200),
            row("GET /api/library/shows", c -> Call.get("/api/library/shows"), 401, 401, 200, 200),
            row("GET /api/library/changes", c -> Call.get("/api/library/changes?since=1"), 401, 401, 200, 200),
            row("GET /api/library/uncategorized", c -> Call.get("/api/library/uncategorized?limit=1"),
                    401, 401, 200, 200),
            row("PUT /api/library/{itemId}", c -> Call.put("/api/library/" + c.itemId(), null), 401, 401, 201, 201),
            row("DELETE /api/library/{itemId}", c -> Call.delete("/api/library/" + c.libraryItemId()),
                    401, 401, 204, 204),

            // Items by id: anyone reads an item page and its job by direct link; editing needs the
            // adder (with the item in their library) or library.editAny (the matrix item was added
            // by the setup admin, so only the admin column may edit it); purging needs library.purge.
            // ItemsContract covers the adder rule.
            row("GET /api/items/search", c -> Call.get("/api/items/search?q=song"), 401, 401, 200, 200),
            // The whole-server search: users; guests and anonymous visitors only from a room (with a
            // roomId; ItemsApiTest and RequestSearchContract cover that path), so 401 here.
            row("GET /api/search", c -> Call.get("/api/search?q=song"), 401, 401, 200, 200),
            row("GET /api/items/{id}", c -> Call.get("/api/items/" + c.itemId()), 200, 200, 200, 200),
            row("PATCH /api/items/{id}", c -> Call.patch("/api/items/" + c.itemId(), "{\"title\":\"Renamed\"}"),
                    401, 401, 403, 200),
            row("DELETE /api/items/{id}", c -> Call.delete("/api/items/" + c.itemId()), 401, 401, 403, 204),
            row("DELETE /api/admin/items/{id}", c -> Call.delete("/api/admin/items/" + c.itemId()), 401, 401, 403, 204),
            row("GET /api/items/{id}/job", c -> Call.get("/api/items/" + c.jobItemId() + "/job"), 200, 200, 200, 200),
            // Undo of a media change: those who may edit; the admin finds nothing to undo (MediaVersionsTest,
            // ItemsContract and ItemsApiTest cover the switch).
            row("POST /api/items/{id}/undo", c -> Call.post("/api/items/" + c.itemId() + "/undo", null),
                    401, 401, 403, 409),
            // A video trim: those who may edit; the matrix item has no kept original, so the admin gets 409
            // (ItemsApiTest and TrimTest cover the trim itself).
            row("POST /api/items/{id}/trim", c -> Call.post("/api/items/" + c.itemId() + "/trim",
                    "{\"videoStartMs\":2000}"), 401, 401, 403, 409),
            // Looking details up online (a fake TrackSplitter that finds one track): signed-in users who may
            // edit the item, never guests (the matrix item is the setup admin's, so the user gets 403). The
            // review's cover and setting it need the caller's own lookup token: a made-up one is 404 / 400
            // (MetadataLookupApiTest covers the real flow).
            row("POST /api/items/{id}/lookup", c -> Call.post("/api/items/" + c.itemId() + "/lookup", "{\"album\":\"Album\"}"),
                    401, 401, 403, 200),
            row("GET /api/items/{id}/lookup/{token}/cover", c -> Call.get("/api/items/" + c.itemId()
                    + "/lookup/made-up/cover"), 401, 401, 404, 404),
            row("PUT /api/items/{id}/cover", c -> Call.put("/api/items/" + c.itemId() + "/cover",
                    "{\"lookupToken\":\"made-up\"}"), 401, 401, 403, 400),
            // Pins: library.pin (not in the default user role; admins hold every permission).
            // Linked media: those who may edit (an empty list is a valid save; ItemLinksApiTest covers the rest).
            row("PUT /api/items/{id}/links", c -> Call.put("/api/items/" + c.itemId() + "/links", "{\"links\":[]}"),
                    401, 401, 403, 200),
            // Find a music video: signed-in users with library.youtube (a fake yt-dlp search); a pick
            // needs a video the caller was offered for that item, so a made-up one is 400
            // (VideoSearchApiTest covers the real flow).
            row("POST /api/items/{id}/video-search", c -> Call.post("/api/items/" + c.itemId() + "/video-search", null),
                    401, 401, 200, 200),
            row("POST /api/items/{id}/video-search/pick", c -> Call.post("/api/items/" + c.itemId()
                    + "/video-search/pick", "{\"videoId\":\"zzzzzzzzzzz\"}"), 401, 401, 400, 400),
            // The YouTube search (header dropdown, search page): signed-in users with library.youtube (the same
            // fake yt-dlp search; YoutubeSearchApiTest covers MVFinder, limits and the setting).
            row("GET /api/youtube/search", c -> Call.get("/api/youtube/search?q=found"), 401, 401, 200, 200),
            row("PUT /api/items/{id}/pin", c -> Call.put("/api/items/" + c.itemId() + "/pin", null), 401, 401, 403, 200),
            row("DELETE /api/items/{id}/pin", c -> Call.delete("/api/items/" + c.itemId() + "/pin"), 401, 401, 403, 200),
            // A view (playback outside a room): whoever may play the item, as for its media files.
            row("POST /api/items/{id}/view", c -> Call.post("/api/items/" + c.itemId() + "/view", null),
                    403, 403, 204, 204),
            // Signed media URLs (players without headers): users only, with the media access rule.
            row("POST /api/items/{id}/media-urls", c -> Call.post("/api/items/" + c.mediaItemId() + "/media-urls",
                    null), 401, 401, 200, 200),
            // Media files: users always; guests and anonymous only for what a room they are in plays (none here).
            row("GET /media/{id}/{file}", c -> Call.get("/media/" + c.mediaItemId() + "/audio.m4a"), 403, 403, 200, 200),
            row("GET /media/{id}/v/{version}/{file}", c -> Call.get("/media/" + c.mediaItemId() + "/v/0/audio.m4a"),
                    403, 403, 200, 200),

            // The caller's own playlists: users only (guests have none); someone else's playlist is
            // 404 (PlaylistsContract covers that). Adding the matrix item needs no permission.
            row("GET /api/playlists", c -> Call.get("/api/playlists?limit=10"), 401, 401, 200, 200),
            row("POST /api/playlists", c -> Call.post("/api/playlists", "{\"name\":\"Mix\"}"), 401, 401, 201, 201),
            row("GET /api/playlists/{id}", c -> Call.get("/api/playlists/" + c.playlistId()), 401, 401, 200, 200),
            row("PATCH /api/playlists/{id}", c -> Call.patch("/api/playlists/" + c.playlistId(),
                    "{\"name\":\"Renamed\"}"), 401, 401, 200, 200),
            row("DELETE /api/playlists/{id}", c -> Call.delete("/api/playlists/" + c.playlistId()), 401, 401, 204, 204),
            row("POST /api/playlists/{id}/entries", c -> Call.post("/api/playlists/" + c.playlistId() + "/entries",
                    "{\"itemId\":\"" + c.itemId() + "\"}"), 401, 401, 201, 201),
            row("PATCH /api/playlists/{id}/entries/{entryId}", c -> Call.patch(c.playlistEntryPath(),
                    "{\"beforeEntryId\":null}"), 401, 401, 200, 200),
            row("DELETE /api/playlists/{id}/entries/{entryId}", c -> Call.delete(c.playlistEntryPath()),
                    401, 401, 204, 204),
            row("POST /api/playlists/{id}/entries/move", c -> {
                String path = c.playlistEntryPath();
                int at = path.lastIndexOf("/entries/");
                return Call.post(path.substring(0, at) + "/entries/move", "{\"entryIds\":[\""
                        + path.substring(at + "/entries/".length()) + "\"],\"beforeEntryId\":null}");
            }, 401, 401, 200, 200),
            row("PUT /api/playlists/order", c -> Call.put("/api/playlists/order", "{\"playlistIds\":[\""
                    + c.playlistId() + "\"],\"beforePlaylistId\":null}"), 401, 401, 204, 204),
            row("GET /api/library/{itemId}/playlists", c -> Call.get("/api/library/" + c.itemId() + "/playlists"),
                    401, 401, 200, 200),
            // Liked Songs: users only (guests can't like).
            row("GET /api/me/likes", c -> Call.get("/api/me/likes"), 401, 401, 200, 200),
            row("GET /api/me/likes/{itemId}", c -> Call.get("/api/me/likes/" + c.itemId()), 401, 401, 200, 200),
            row("PUT /api/me/likes/{itemId}", c -> Call.put("/api/me/likes/" + c.itemId(), null), 401, 401, 201, 201),
            row("DELETE /api/me/likes/{itemId}", c -> Call.delete("/api/me/likes/" + c.itemId()), 401, 401, 204, 204),

            // Other users' libraries and playlists, read-only: library.viewAll (admins only by
            // default). UserLibrariesContract covers the contents.
            admin("GET /api/users", c -> Call.get("/api/users?q=target&limit=10"), 200),
            admin("GET /api/users/{id}/library", c -> Call.get("/api/users/" + c.targetUserId() + "/library?q=x"), 200),
            admin("GET /api/users/{id}/playlists", c -> Call.get("/api/users/" + c.targetUserId() + "/playlists"),
                    200),
            admin("GET /api/users/{id}/playlists/{playlistId}", c -> Call.get(c.ownPlaylistPathForViewAll()), 200),

            // Rooms (M3). Everyone lists rooms and reads a public one; creating needs rooms.create
            // (the default user role has it). The other rows act on a public room of the setup
            // admin: changing it is the owner's alone (so even an admin gets 403); deleting it,
            // its member list and its roles are open to its owner and moderators, which an admin
            // is everywhere through rooms.moderateAny. RoomsContract covers the room roles.
            row("GET /api/rooms", c -> Call.get("/api/rooms?limit=10"), 200, 200, 200, 200),
            row("POST /api/rooms", c -> Call.post("/api/rooms", "{\"name\":\"Room " + c.n + "\"}"), 401, 401, 201, 201),
            row("GET /api/rooms/{room}", c -> Call.get("/api/rooms/" + c.rootRoomSlug()), 200, 200, 200, 200),
            row("PATCH /api/rooms/{room}", c -> Call.patch("/api/rooms/" + c.rootRoomSlug(), "{\"name\":\"Renamed\"}"),
                    401, 401, 403, 403),
            row("DELETE /api/rooms/{room}", c -> Call.delete("/api/rooms/" + c.rootRoomSlug()), 401, 401, 403, 204),
            row("GET /api/rooms/{room}/members", c -> Call.get("/api/rooms/" + c.rootRoomSlug() + "/members"),
                    401, 401, 403, 200),
            row("PUT /api/rooms/{room}/members/{userId}", c -> Call.put("/api/rooms/" + c.rootRoomSlug() + "/members/"
                    + c.targetUserId(), "{\"role\":\"member\"}"), 401, 401, 403, 201),
            row("DELETE /api/rooms/{room}/members/{userId}", c -> Call.delete(c.rootRoomMemberPath()),
                    401, 401, 403, 204),
            // Adding a member by username: as PUT by id (owner and moderators).
            row("POST /api/rooms/{room}/members", c -> Call.post("/api/rooms/" + c.rootRoomSlug() + "/members",
                    "{\"username\":\"" + c.targetUsername() + "\",\"role\":\"member\"}"), 401, 401, 403, 201),
            // The server switches behind the room settings, for the management view: owner and moderators.
            row("GET /api/rooms/{room}/server-switches", c -> Call.get("/api/rooms/" + c.rootRoomSlug()
                    + "/server-switches"), 401, 401, 403, 200),
            // Guest bans: owner and moderators (an admin through rooms.moderateAny). RoomGuestsContract
            // covers moderators and members.
            row("GET /api/rooms/{room}/guest-bans", c -> Call.get("/api/rooms/" + c.rootRoomSlug() + "/guest-bans"),
                    401, 401, 403, 200),
            row("GET /api/rooms/{room}/guest-bans/{guestId}", c -> Call.get(c.rootRoomGuestBanPath(false)),
                    401, 401, 403, 200),
            row("PUT /api/rooms/{room}/guest-bans/{guestId}", c -> Call.put(c.rootRoomGuestBanPath(false), null),
                    401, 401, 403, 201),
            row("DELETE /api/rooms/{room}/guest-bans/{guestId}", c -> Call.delete(c.rootRoomGuestBanPath(true)),
                    401, 401, 403, 204),
            // Bans and timeouts of users and guests (docs/rooms.md#bans-and-timeouts): owner and
            // moderators. RoomGuestsContract and RoomsApiTest cover the rules.
            row("GET /api/rooms/{room}/bans", c -> Call.get("/api/rooms/" + c.sharedRoomSlug() + "/bans"),
                    401, 401, 403, 200),
            row("GET /api/rooms/{room}/bans/users/{userId}", c -> Call.get(c.rootRoomUserBanPath(true)),
                    401, 401, 403, 200),
            row("PUT /api/rooms/{room}/bans/users/{userId}", c -> Call.put(c.rootRoomUserBanPath(false),
                    "{\"durationMs\":60000}"), 401, 401, 403, 201),
            row("DELETE /api/rooms/{room}/bans/users/{userId}", c -> Call.delete(c.rootRoomUserBanPath(true)),
                    401, 401, 403, 204),
            row("GET /api/rooms/{room}/bans/guests/{guestId}", c -> Call.get(c.sharedRoomGuestBanPath(false)),
                    401, 401, 403, 200),
            row("PUT /api/rooms/{room}/bans/guests/{guestId}", c -> Call.put(c.sharedRoomGuestBanPath(false),
                    "{\"durationMs\":60000}"), 401, 401, 403, 201),
            row("DELETE /api/rooms/{room}/bans/guests/{guestId}", c -> Call.delete(c.sharedRoomGuestBanPath(true)),
                    401, 401, 403, 204),
            // Request search: anyone who may open the room and request from the library (guests and
            // anonymous visitors by guests.canRequestLibrary, on by default). RequestSearchContract
            // covers the scopes and refusals.
            row("GET /api/rooms/{room}/search", c -> Call.get("/api/rooms/" + c.rootRoomSlug() + "/search?q=x"),
                    200, 200, 200, 200),
            // The room's YouTube search (the room view's request search): anyone who may request YouTube links
            // in the room (guests by guests.canYoutube, off by default; RoomYoutubeSearchApiTest covers the
            // guest rules, bans, the limit and MVFinder for guests).
            row("GET /api/rooms/{room}/youtube-search", c -> Call.get("/api/rooms/" + c.rootRoomSlug()
                    + "/youtube-search?q=found"), 403, 403, 200, 200),
            // The room's history: anyone who may open the room (RoomHistoryContract covers the rows
            // and the per-viewer flags).
            row("GET /api/rooms/{room}/history", c -> Call.get("/api/rooms/" + c.rootRoomSlug() + "/history"),
                    200, 200, 200, 200),

            // Autoplay selections (AutoplaySelectionsContract covers roles and visibility): anyone who
            // may open the room reads them and the selected playlists; selecting needs a user the
            // room's autoplay.selectors allows (default: the owner only, so not rooms.moderateAny);
            // deselecting and clearing one's own never need it.
            row("GET /api/rooms/{room}/autoplay", c -> Call.get("/api/rooms/" + c.rootRoomSlug() + "/autoplay"),
                    200, 200, 200, 200),
            row("GET /api/rooms/{room}/autoplay/playlists/{playlistId}", c -> Call.get(c.rootSelectedPlaylistPath()),
                    200, 200, 200, 200),
            row("PUT /api/rooms/{room}/autoplay/playlists/{playlistId}", c -> Call.put("/api/rooms/"
                    + c.rootRoomSlug() + "/autoplay/playlists/" + c.playlistId(), null), 401, 401, 403, 403),
            row("DELETE /api/rooms/{room}/autoplay/playlists/{playlistId}", c -> Call.delete("/api/rooms/"
                    + c.rootRoomSlug() + "/autoplay/playlists/0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5d"), 401, 401, 200, 200),
            row("PUT /api/rooms/{room}/autoplay/mine", c -> Call.put("/api/rooms/" + c.rootRoomSlug()
                    + "/autoplay/mine", "{\"playlistIds\":[]}"), 401, 401, 200, 200),
            // Resume autoplay after it stopped because nobody was there: as selecting (owner only by
            // default; AutoplayContract covers the rule, RoomSocketTest the autoplay.resume message).
            row("POST /api/rooms/{room}/autoplay/resume", c -> Call.post("/api/rooms/" + c.rootRoomSlug()
                    + "/autoplay/resume", null), 401, 401, 403, 403),

            // The alone state and the own play history: users only (guests have none). A fresh
            // user isn't in a room, so leaving is 409 not_in_room (AloneSessionsContract covers it).
            row("GET /api/me/play-session", c -> Call.get("/api/me/play-session"), 401, 401, 200, 200),
            row("POST /api/me/play-session/join", c -> Call.post("/api/me/play-session/join", "{\"room\":\""
                    + c.rootRoomSlug() + "\"}"), 401, 401, 200, 200),
            row("POST /api/me/play-session/leave", c -> Call.post("/api/me/play-session/leave", "{\"choice\":\"restore\"}"),
                    401, 401, 409, 409),
            row("GET /api/me/history", c -> Call.get("/api/me/history"), 401, 401, 200, 200),
            // Plays an app reports (offline or its local alone mode): users only, like the history
            // (AloneSessionsContract covers the rules).
            row("POST /api/me/plays", c -> Call.post("/api/me/plays", "{\"plays\":[]}"), 401, 401, 200, 200),

            // The M0 WebSocket test page: open to everyone.
            row("GET /ws/echo", c -> Call.socket("/ws/echo"), WS_UPGRADED, WS_UPGRADED, WS_UPGRADED, WS_UPGRADED),
            row("GET /ws", c -> Call.socket("/ws"), WS_UPGRADED, WS_UPGRADED, WS_UPGRADED, WS_UPGRADED),
            row("GET /test/ws-echo/closes", c -> Call.get("/test/ws-echo/closes?tag=matrix"), 200, 200, 200, 200),
            row("POST /test/ws-echo/report", c -> Call.post("/test/ws-echo/report", "{\"ok\":true}"), 204, 204, 204, 204),
            // The room page's listen-mode diagnostics report: anyone may send one (it is only logged).
            row("POST /api/diagnostics", c -> Call.post("/api/diagnostics", "{\"ref\":\"matrix\"}"), 204, 204, 204, 204),

            // The room's QR short link (→ 302 to the room view in remote mode): open to everyone;
            // the view then calls /api/rooms/{room}, which applies the room's visibility.
            row("GET /r/{slug}", c -> Call.get("/r/" + c.rootRoomSlug()), 302, 302, 302, 302),

            // Static files, and the single-page app's document for every UI path (the item, room
            // and room management views included, MainRouterTest): open to everyone; the views
            // check through the API.
            row("GET /{path...}", c -> Call.get("/rooms/" + c.rootRoomSlug() + "/manage"), 200, 200, 200, 200));

    // ------------------------------------------------------------------ fixture

    @TempDir
    Path dir;

    private StaticFiles staticFiles;
    private Database database;
    private Router router;
    private WebServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final TestClock clock = new TestClock(System.currentTimeMillis());
    private String root; // sid cookie of the setup admin
    private String adminRoleId;
    private int counter;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new ConfigLoader(Map.of("PATH", "", "TOGETHERTUNES_HTTP_PUBLIC_BASE_URL", PUBLIC_BASE_URL), 4, dir)
                .load(null).config();
        staticFiles = StaticFiles.fromClasspath(PermissionMatrixTest.class.getClassLoader(), dir);
        database = Database.open("jdbc:sqlite:" + dir.resolve("test.db"));
        MigrationRunner.migrate(database);
        BuiltinRoles.ensure(database);
        Settings settings = new Settings(database, config);
        ActorResolver actors = new ActorResolver(database, settings, clock, config.secureCookies());
        Passwords passwords = new Passwords(new Passwords.Params(64, 1, 1));
        Accounts accounts = new Accounts(database, passwords, clock);
        Sessions sessions = new Sessions(database, clock);
        Users users = new Users(database, passwords, clock);
        Permissions permissions = new Permissions(database, settings);
        Guests guests = new Guests(database, settings, config.secureCookies());
        AuthRateLimits limits = new AuthRateLimits(new RateLimiter("setup", 100_000, 1, clock),
                new RateLimiter("register", 100_000, 1, clock), new RateLimiter("login", 100_000, 1, clock));
        TestUploads.RoomsWiring roomsWiring = TestUploads.rooms(database, dir, config, settings,
                permissions, actors, new IdentityTickets(), clock);
        // Account deletion (DELETE /api/me, DELETE /api/admin/users/{id}).
        io.siggi.togethertunes.rooms.AccountDeletion deletion = new io.siggi.togethertunes.rooms.AccountDeletion(
                database, users, roomsWiring.registry(), roomsWiring.api(), clock).sockets(roomsWiring.socket());
        MeApi me = withUserSettings(new MeApi(accounts, users, permissions, guests, settings, new IdentityTickets()),
                accounts, permissions);
        me.accountDeleter(deletion);
        AdminApi admin = TestUploads.withLibraryImport(new AdminApi(database, accounts, users, new Roles(database),
                permissions, settings), database, dir, config, permissions, List.of(importSource()), clock);
        admin.accountDeleter(deletion);
        admin.userPurge(new io.siggi.togethertunes.auth.UserPurge(database, clock));
        router = Main.router(config, staticFiles, actors,
                new SetupApi(accounts, sessions, config.secureCookies(), limits),
                invitingAuth(new AuthApi(accounts, sessions, settings, config.secureCookies(), limits),
                        permissions, config, accounts, me),
                new SessionsApi(sessions, accounts, config.secureCookies()),
                me,
                admin,
                TestUploads.providersApi(database, config, settings, accounts),
                AdminActivityApi.create(database, guests, permissions, clock),
                TestUploads.api(database, dir, config, permissions, clock),
                TestUploads.youtubeApi(database, config, permissions, clock),
                TestUploads.libraryApi(database, config, permissions, clock),
                TestUploads.itemsApi(database, dir, permissions, clock, roomsWiring.guests()),
                TestUploads.playlistsApi(database, config, permissions, clock),
                TestUploads.userLibrariesApi(database, config, permissions, clock),
                TestUploads.mediaApi(database, dir, io.siggi.togethertunes.rooms.GuestMediaAccess.USERS_ONLY),
                roomsWiring.api(), roomsWiring.socket());
        server = WebServer.start("127.0.0.1", 0, router, dir.toFile());

        HttpResponse<String> setup = send(null, null, Call.post("/api/setup",
                "{\"username\":\"root\",\"password\":\"root-password\"}"));
        assertEquals(201, setup.statusCode(), setup.body());
        root = cookie(setup, "sid");
        ok(Call.patch("/api/admin/settings", "{\"registration.mode\":\"open\",\"guests.allowCustomNames\":true}"));
        for (JsonElement e : json(ok(Call.get("/api/admin/roles"))).getAsJsonArray("items")) {
            if (e.getAsJsonObject().get("name").getAsString().equals(BuiltinRoles.ADMIN)) {
                adminRoleId = e.getAsJsonObject().get("id").getAsString();
            }
        }
        assertTrue(adminRoleId != null, "the admin role exists");
    }

    /** A library export with no tracks, under the allowed import path. */
    private Path importSource() {
        Path export = dir.resolve("import-source");
        try {
            if (!java.nio.file.Files.exists(export.resolve("Library.xml"))) {
                java.nio.file.Files.createDirectories(export);
                java.nio.file.Files.writeString(export.resolve("Library.xml"),
                        "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>Tracks</key><dict/></dict></plist>");
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return export;
    }

    private MeApi withUserSettings(MeApi me, Accounts accounts, Permissions permissions) {
        me.userSettings(new UserSettingsApi(new UserSettings(database, clock)));
        me.devices(new io.siggi.togethertunes.auth.UserDevicesApi(
                new io.siggi.togethertunes.auth.UserDevices(database, clock), null));
        me.avatars(new io.siggi.togethertunes.auth.AvatarsApi(new io.siggi.togethertunes.auth.Avatars(database,
                dir.resolve("data").resolve("avatars"), dir.resolve("data").resolve("tmp"),
                new io.siggi.togethertunes.ingest.Tools(TestUploads.onPath("ffmpeg"), null), clock),
                accounts, permissions));
        return me;
    }

    private AuthApi invitingAuth(AuthApi auth, Permissions permissions, Config config, Accounts accounts, MeApi me) {
        Invites invites = new Invites(database, clock);
        auth.invites(invites, new InvitesApi(invites, permissions, config.publicBaseUrl()));
        // The app login (docs/auth.md#app-login).
        auth.appLogin(new io.siggi.togethertunes.auth.AppLoginApi(new io.siggi.togethertunes.auth.AppLogin(database, clock),
                accounts, me, config.publicBaseUrl(), "test"));
        return auth;
    }

    @AfterEach
    void tearDown() {
        server.close();
        staticFiles.close();
        database.close();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void everyRouteHasARow() {
        Set<String> rows = new TreeSet<>();
        for (Row r : MATRIX) {
            assertTrue(rows.add(r.route()), "duplicate row " + r.route());
        }
        assertEquals(new TreeSet<>(router.routes()), rows, "the matrix names exactly the router's routes");
    }

    @ParameterizedTest(name = "guests identified by {0}")
    @ValueSource(strings = {"cookie", "ip"})
    void everyActorGetsTheExpectedStatus(String identifyBy) throws Exception {
        ok(Call.patch("/api/admin/settings", "{\"guests.identifyBy\":\"" + identifyBy + "\"}"));
        List<String> wrong = new ArrayList<>();
        for (Row row : MATRIX) {
            for (Who who : Who.values()) {
                Cell cell = newCell(who);
                Call call = row.call().apply(cell);
                assertEquals(row.route(), routeOf(call), "the row's call reaches its route");
                Result got = cell.perform(call);
                int want = row.expected(who);
                if (got.status() != want) {
                    wrong.add(row.route() + " as " + who + ": want " + want + ", got " + got.status() + " " + got.body());
                } else if ((want == 401 || want == 403) && got.errorCode() == null) {
                    wrong.add(row.route() + " as " + who + ": " + want + " without an error code: " + got.body());
                }
            }
        }
        assertEquals(List.of(), wrong, "permission matrix mismatches (guests by " + identifyBy + ")");
    }

    /**
     * An import token (docs/auth.md#import-tokens) is never a session: on every route but
     * {@code POST /api/imports/youtube} it is refused with {@code 403 token_not_allowed}, or (a route
     * that never asks who the caller is) the route answers as it does for anonymous callers.
     */
    @Test
    void importTokensWorkOnlyForImports() throws Exception {
        Cell owner = newCell(Who.USER);
        String token = json(owner.perform(Call.post("/api/me/import-tokens", "{\"name\":\"Phone\"}")).body())
                .get("token").getAsString();
        List<String> wrong = new ArrayList<>();
        for (Row row : MATRIX) {
            Cell cell = newCell(Who.USER);
            Call call = row.call().apply(cell);
            if (call.websocket()) {
                continue; // the upgrade resolves through the same hook; SessionsContract covers resolve()
            }
            Cell bearer = new Cell(Who.ANONYMOUS, ++counter);
            Result got = bearer.perform(call.withHeader("Authorization", "Bearer " + token));
            if (row.route().equals("POST /api/imports/youtube")) {
                if (got.status() == 401 || got.status() == 403) {
                    wrong.add(row.route() + ": the import route refused the token: " + got.body());
                }
                continue;
            }
            boolean refused = got.status() == 403 && "token_not_allowed".equals(got.errorCode());
            if (!refused && got.status() != row.anonymous()) {
                wrong.add(row.route() + ": got " + got.status() + " " + got.body());
            }
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * {@code PUT /api/items/{id}/cover} with an image body (Replace artwork, not the lookup's JSON the
     * matrix row sends): the same edit right, never guests; a body that isn't an image is 400.
     */
    @Test
    void replaceArtworkFollowsTheEditRight() throws Exception {
        Map<Who, Integer> want = Map.of(Who.ANONYMOUS, 401, Who.GUEST, 401, Who.USER, 403, Who.ADMIN, 400);
        Map<Who, Integer> got = new LinkedHashMap<>();
        for (Who who : Who.values()) {
            Cell cell = newCell(who);
            Call call = Call.put("/api/items/" + cell.itemId() + "/cover", "not an image")
                    .withHeader("Content-Type", "application/octet-stream");
            Result r = cell.perform(call);
            got.put(who, r.status());
            if (who == Who.ADMIN) {
                assertEquals("invalid_image", r.errorCode(), r.body());
            }
        }
        assertEquals(want, got);
    }

    @Test
    void callerKindsAreWhatTheyClaim() throws Exception {
        Map<Who, String> kinds = new LinkedHashMap<>();
        for (String identifyBy : List.of("cookie", "ip")) {
            ok(Call.patch("/api/admin/settings", "{\"guests.identifyBy\":\"" + identifyBy + "\"}"));
            for (Who who : Who.values()) {
                Cell cell = newCell(who);
                JsonObject me = json(cell.perform(Call.get("/api/me")).body());
                kinds.put(who, me.get("kind").getAsString());
                if (who == Who.ADMIN || who == Who.USER) {
                    boolean holdsAdminUsers = me.getAsJsonArray("permissions").asList().stream()
                            .anyMatch(p -> p.getAsString().equals("admin.users"));
                    assertEquals(who == Who.ADMIN, holdsAdminUsers, who + " " + me);
                }
            }
            assertEquals(Map.of(Who.ANONYMOUS, "anonymous", Who.GUEST, "guest", Who.USER, "user", Who.ADMIN, "user"),
                    kinds, "guests by " + identifyBy);
        }
    }

    // ------------------------------------------------------------------ cells

    /**
     * One cell's caller and targets. Targets are created lazily, by the setup admin, so each cell
     * only pays for what its row uses.
     */
    /** See {@link Cell#sharedRoomSlug}. */
    private String sharedRoomSlug;

    final class Cell {
        /** A check request for the empty export in {@link #importSource()}. */
        String importSourceJson() {
            return "{\"source\":{\"path\":\"" + importSource().toString().replace("\\", "\\\\") + "\"}}";
        }

        final Who who;
        final int n;
        final String ip;
        final String password;
        String cookie; // "sid=…" or "gid=…", or null
        private String targetUserId;
        private String targetUsername;
        private String targetRoleId;
        private String targetProviderId;

        Cell(Who who, int n) {
            this.who = who;
            this.n = n;
            this.ip = "2001:db8:0:" + Integer.toHexString(n) + "::1"; // its own /64, so IP-mode guests never share a key
            this.password = "password-" + n + "-long";
        }

        /** A username and password nobody has used yet. */
        String newAccountJson() {
            return "{\"username\":\"new-" + n + "\",\"password\":\"new-password-" + n + "\"}";
        }

        /** The credentials of this cell's target user. */
        String targetCredentialsJson() throws RuntimeException {
            targetUserId();
            return "{\"username\":\"" + targetUsername + "\",\"password\":\"target-password\"}";
        }

        String selfRenameJson() {
            return who == Who.GUEST || who == Who.ANONYMOUS ? "{\"name\":\"Guest " + n + "\"}"
                    : "{\"displayName\":\"Person " + n + "\"}";
        }

        String guestRenameJson() {
            return "{\"name\":\"Guest " + n + "\"}";
        }

        String passwordChangeJson() {
            return "{\"currentPassword\":\"" + password + "\",\"newPassword\":\"" + password + "-changed\"}";
        }

        /** Another live session of the caller (for a user or admin), or a random id otherwise. */
        String spareSessionId() {
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b";
                }
                login("user-" + n, password);
                for (JsonElement e : json(perform(Call.get("/api/me/sessions")).body()).getAsJsonArray("items")) {
                    JsonObject s = e.getAsJsonObject();
                    if (!s.get("current").getAsBoolean()) {
                        return s.get("id").getAsString();
                    }
                }
                throw new AssertionError("no spare session");
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** An import token of the caller (for a user or admin), or a random id otherwise. */
        String spareImportTokenId() {
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b";
                }
                Result made = perform(Call.post("/api/me/import-tokens", "{\"name\":\"Spare\"}"));
                return json(made.body()).get("id").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * A linked login of the caller (for a user or admin, who also has a password, so it can be
         * removed), or a random id otherwise.
         */
        String spareIdentityId() {
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b";
                }
                String userId = json(perform(Call.get("/api/me")).body()).get("id").getAsString();
                Identities identities = new Identities(database, clock);
                identities.link(new Providers(database, new SecretCipher(new byte[32])).get(targetProviderId()),
                        new Identities.ProviderIdentity("subject-" + n, null, null, null), userId, null);
                return identities.list(userId).get(0).id();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        /** A user nobody else touches. */
        String targetUserId() {
            if (targetUserId == null) {
                try {
                    targetUsername = "target-" + n;
                    HttpResponse<String> r = send(null, ip, Call.post("/api/auth/register",
                            "{\"username\":\"" + targetUsername + "\",\"password\":\"target-password\"}"));
                    assertEquals(201, r.statusCode(), r.body());
                    targetUserId = json(r.body()).getAsJsonObject("user").get("id").getAsString();
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            return targetUserId;
        }

        /** The username of this cell's target user. */
        String targetUsername() {
            targetUserId();
            return targetUsername;
        }

        /**
         * An upload of 10 bytes started by this caller (a user or admin), or a made-up id for
         * callers who can't start one.
         */
        String uploadId() {
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b";
                }
                HttpResponse<String> r = send(cookie, ip, Call.post("/api/uploads",
                        "{\"filename\":\"song.mp3\",\"size\":10}"));
                assertEquals(201, r.statusCode(), r.body());
                return json(r.body()).get("uploadId").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** A library export zip upload of 5 bytes (none received yet), started by the setup admin. */
        String importUploadId() {
            try {
                HttpResponse<String> r = ok(Call.post("/api/admin/library-import/uploads",
                        "{\"filename\":\"export.zip\",\"size\":5}"));
                return json(r.body()).get("uploadId").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** A new ready audio item (in nobody's library). */
        String itemId() {
            try {
                String id = UuidV7.newId();
                database.write(c -> {
                    try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO items (id, kind, title,"
                            + " source, added_by_user_id, added_at, status, output_profile, last_referenced_at)"
                            + " SELECT ?, 'audio', 'Song', 'upload', id, 1, 'ready', '720p30', 1 FROM users"
                            + " WHERE username = 'root'")) {
                        ps.setString(1, id);
                        assertEquals(1, ps.executeUpdate());
                    }
                    return null;
                });
                return id;
            } catch (java.sql.SQLException e) {
                throw new RuntimeException(e);
            }
        }

        /** A new ready audio item with an {@code audio.m4a} on disk. */
        String mediaItemId() {
            String id = itemId();
            try {
                Path itemDir = dir.resolve("data").resolve("media").resolve(id);
                java.nio.file.Files.createDirectories(itemDir);
                java.nio.file.Files.write(itemDir.resolve("audio.m4a"), new byte[16]);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return id;
        }

        /** A new item with a finished ingest job. */
        String jobItemId() {
            String id = itemId();
            try {
                database.write(c -> {
                    try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO ingest_jobs (id, item_id, kind,"
                            + " state, attempts, progress, created_at, started_at, finished_at, log)"
                            + " VALUES (?, ?, 'upload', 'done', 1, 1, 1, 1, 2, 'log')")) {
                        ps.setString(1, UuidV7.newId());
                        ps.setString(2, id);
                        assertEquals(1, ps.executeUpdate());
                    }
                    return null;
                });
            } catch (java.sql.SQLException e) {
                throw new RuntimeException(e);
            }
            return id;
        }

        /** A new item in this caller's library (a user or admin), or in nobody's. */
        String libraryItemId() {
            String id = itemId();
            try {
                if (cookie != null && cookie.startsWith("sid=")) {
                    HttpResponse<String> r = send(cookie, ip, Call.put("/api/library/" + id, null));
                    assertEquals(201, r.statusCode(), r.body());
                }
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
            return id;
        }

        /** A new playlist of this caller (a user or admin), or a made-up id for other callers. */
        String playlistId() {
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5c";
                }
                HttpResponse<String> r = send(cookie, ip, Call.post("/api/playlists", "{\"name\":\"List " + n + "\"}"));
                assertEquals(201, r.statusCode(), r.body());
                return json(r.body()).get("id").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * {@code /api/users/{id}/playlists/{playlistId}} for a new playlist of this caller (a user
         * or admin), or made-up ids for other callers.
         */
        String ownPlaylistPathForViewAll() {
            String playlistId = playlistId();
            try {
                String userId = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5e";
                if (cookie != null && cookie.startsWith("sid=")) {
                    HttpResponse<String> r = send(cookie, ip, Call.get("/api/me"));
                    assertEquals(200, r.statusCode(), r.body());
                    userId = json(r.body()).get("id").getAsString();
                }
                return "/api/users/" + userId + "/playlists/" + playlistId;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** The path of an entry in a new playlist of this caller (made-up ids for other callers). */
        String playlistEntryPath() {
            String playlistId = playlistId();
            try {
                if (cookie == null || !cookie.startsWith("sid=")) {
                    return "/api/playlists/" + playlistId + "/entries/0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5d";
                }
                HttpResponse<String> r = send(cookie, ip, Call.post("/api/playlists/" + playlistId + "/entries",
                        "{\"itemId\":\"" + itemId() + "\"}"));
                assertEquals(201, r.statusCode(), r.body());
                return "/api/playlists/" + playlistId + "/entries/" + json(r.body()).get("id").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** The slug of a new public room of the setup admin. */
        String rootRoomSlug() {
            try {
                return json(ok(Call.post("/api/rooms", "{\"name\":\"Root room " + n + "\",\"visibility\":\"public\"}"))
                        .body()).get("slug").getAsString();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * {@code /api/rooms/{room}/autoplay/playlists/{id}} for a new public room of the setup admin
         * and a playlist of the setup admin selected there.
         */
        String rootSelectedPlaylistPath() {
            try {
                String playlistId = json(ok(Call.post("/api/playlists", "{\"name\":\"Root list " + n + "\"}")).body())
                        .get("id").getAsString();
                String path = "/api/rooms/" + rootRoomSlug() + "/autoplay/playlists/" + playlistId;
                ok(Call.put(path, null));
                return path;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** The member path of this cell's target user, a member of a new public room of the setup admin. */
        String rootRoomMemberPath() {
            try {
                String path = "/api/rooms/" + rootRoomSlug() + "/members/" + targetUserId();
                ok(Call.put(path, "{\"role\":\"member\"}"));
                return path;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * {@code /api/rooms/{room}/guest-bans/{guestId}} for a new public room of the setup admin and
         * a new guest (made from another address); with {@code banned}, the guest is banned there.
         */
        String rootRoomGuestBanPath(boolean banned) {
            try {
                HttpResponse<String> r = send(null, "2001:db8:1:" + Integer.toHexString(n) + "::7",
                        Call.post("/api/me/guest", null));
                assertTrue(r.statusCode() / 100 == 2, r.body());
                String path = "/api/rooms/" + rootRoomSlug() + "/guest-bans/" + json(r.body()).get("id").getAsString();
                if (banned) {
                    ok(Call.put(path, null));
                }
                return path;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * {@code /api/rooms/{room}/bans/users/{userId}} for this cell's target user in the shared public
         * room of the setup admin; with {@code banned}, the user is banned there.
         */
        String rootRoomUserBanPath(boolean banned) {
            try {
                String path = "/api/rooms/" + sharedRoomSlug() + "/bans/users/" + targetUserId();
                if (banned) {
                    ok(Call.put(path, null));
                }
                return path;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /**
         * One public room of the setup admin shared by the cells whose targets are their own anyway
         * (bans of the cell's target user or a new guest), so the admin stays under the
         * {@value io.siggi.togethertunes.rooms.Rooms#MAX_OWNED} rooms anyone may own.
         */
        String sharedRoomSlug() {
            if (sharedRoomSlug == null) {
                try {
                    sharedRoomSlug = json(ok(Call.post("/api/rooms", "{\"name\":\"Shared room\","
                            + "\"visibility\":\"public\"}")).body()).get("slug").getAsString();
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            return sharedRoomSlug;
        }

        /** {@link #rootRoomGuestBanPath} under {@code /bans/guests/} in the {@link #sharedRoomSlug shared room}. */
        String sharedRoomGuestBanPath(boolean banned) {
            try {
                HttpResponse<String> r = send(null, "2001:db8:1:" + Integer.toHexString(n) + "::7",
                        Call.post("/api/me/guest", null));
                assertTrue(r.statusCode() / 100 == 2, r.body());
                String path = "/api/rooms/" + sharedRoomSlug() + "/bans/guests/" + json(r.body()).get("id").getAsString();
                if (banned) {
                    ok(Call.put(path, null));
                }
                return path;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        /** A new login provider's settings, with a slug of its own. */
        String newProviderJson() {
            return "{\"slug\":\"p" + n + "\",\"displayName\":\"Provider " + n
                    + "\",\"issuer\":\"https://idp.example\",\"clientId\":\"client\",\"clientSecret\":\"secret\"}";
        }

        /** A login provider nobody else touches. */
        String targetProviderId() {
            if (targetProviderId == null) {
                try {
                    targetProviderId = json(ok(Call.post("/api/admin/providers",
                            "{\"slug\":\"target-" + n + "\",\"displayName\":\"Target\",\"issuer\":\"https://idp.example\","
                                    + "\"clientId\":\"client\"}")).body()).get("id").getAsString();
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            return targetProviderId;
        }

        /** A custom role nobody else touches. */
        String targetRoleId() {
            if (targetRoleId == null) {
                try {
                    targetRoleId = json(ok(Call.post("/api/admin/roles", "{\"name\":\"target " + n + "\"}")).body())
                            .get("id").getAsString();
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            return targetRoleId;
        }

        Result perform(Call call) throws IOException, InterruptedException {
            if (call.websocket()) {
                return openSocket(call.path());
            }
            HttpResponse<String> r = send(cookie, ip, call);
            return new Result(r.statusCode(), r.body());
        }

        private Result openSocket(String path) {
            WebsocketHeaders headers = new WebsocketHeaders();
            headers.setHeader("Origin", PUBLIC_BASE_URL);
            headers.setHeader("X-Forwarded-For", ip);
            if (cookie != null) {
                headers.setHeader("Cookie", cookie);
            }
            try (SimpleWebsocket ws = new WebSocketConnector()
                    .connect(URI.create("ws://127.0.0.1:" + server.port() + path + "?tag=matrix"), headers)) {
                if (path.equals("/ws/echo")) {
                    ws.send(WebSocketMessage.create("ping " + n));
                    assertEquals("ping " + n, ws.read().getText());
                } else {
                    // the room socket starts by saying who it thinks the caller is
                    String first = ws.read().getText();
                    assertTrue(first.startsWith("{\"type\":\"identity\""), first);
                }
                return new Result(WS_UPGRADED, "");
            } catch (Exception e) {
                return new Result(-1, String.valueOf(e));
            }
        }

        private void login(String username, String pw) throws IOException, InterruptedException {
            HttpResponse<String> r = send(null, ip, Call.post("/api/auth/login",
                    "{\"username\":\"" + username + "\",\"password\":\"" + pw + "\"}"));
            assertEquals(200, r.statusCode(), r.body());
            if (cookie == null) {
                cookie = cookie(r, "sid");
            }
        }
    }

    record Result(int status, String body) {
        String errorCode() {
            try {
                JsonObject error = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("error");
                return error == null ? null : error.get("code").getAsString();
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    /** A fresh caller of the given kind, on its own IP (so IP-mode guests don't share one). */
    private Cell newCell(Who who) throws Exception {
        Cell cell = new Cell(who, ++counter);
        switch (who) {
            case ANONYMOUS -> {
            }
            case GUEST -> {
                HttpResponse<String> r = send(null, cell.ip, Call.post("/api/me/guest", null));
                assertEquals(201, r.statusCode(), r.body());
                cell.cookie = r.headers().allValues("Set-Cookie").stream().anyMatch(c -> c.startsWith("gid="))
                        ? cookie(r, "gid") : null; // IP mode: the IP alone identifies the guest
            }
            case USER, ADMIN -> {
                HttpResponse<String> r = send(null, cell.ip, Call.post("/api/auth/register",
                        "{\"username\":\"user-" + cell.n + "\",\"password\":\"" + cell.password + "\"}"));
                assertEquals(201, r.statusCode(), r.body());
                cell.cookie = cookie(r, "sid");
                if (who == Who.ADMIN) {
                    String id = json(r.body()).getAsJsonObject("user").get("id").getAsString();
                    ok(Call.put("/api/admin/users/" + id + "/roles", "{\"roleIds\":[\"" + adminRoleId + "\"]}"));
                }
            }
        }
        return cell;
    }

    // ------------------------------------------------------------------ helpers

    /** Calls as the setup admin and requires a 2xx. */
    private HttpResponse<String> ok(Call call) throws IOException, InterruptedException {
        HttpResponse<String> r = send(root, "192.0.2.1", call);
        assertTrue(r.statusCode() / 100 == 2, call + ": " + r.statusCode() + " " + r.body());
        return r;
    }

    private HttpResponse<String> send(String cookie, String forwardedFor, Call call)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + call.path()))
                .method(call.method(), call.body() == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(call.body()))
                .header("Origin", PUBLIC_BASE_URL);
        if (call.body() != null && !call.headers().containsKey("Content-Type")) {
            b.header("Content-Type", "application/json");
        }
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        if (forwardedFor != null) {
            b.header("X-Forwarded-For", forwardedFor); // the loopback peer is a trusted proxy
        }
        call.headers().forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The route ({@code "METHOD pattern"}) that answers {@code call}, as the router picks it. */
    private String routeOf(Call call) {
        String path = call.path();
        String bare = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        String best = null;
        io.siggi.togethertunes.http.PathPattern bestPattern = null;
        for (String route : router.routes()) {
            int space = route.indexOf(' ');
            if (!route.substring(0, space).equals(call.method())) {
                continue;
            }
            io.siggi.togethertunes.http.PathPattern p =
                    io.siggi.togethertunes.http.PathPattern.parse(route.substring(space + 1));
            if (p.match(bare) != null && (bestPattern == null || p.compareTo(bestPattern) < 0)) {
                best = route;
                bestPattern = p;
            }
        }
        return best == null ? call.method() + " (no route) " + bare : best;
    }

    private static JsonObject json(HttpResponse<String> r) {
        return json(r.body());
    }

    private static JsonObject json(String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    private static String cookie(HttpResponse<String> r, String name) {
        for (String c : r.headers().allValues("Set-Cookie")) {
            if (c.startsWith(name + "=")) {
                return c.substring(0, c.indexOf(';'));
            }
        }
        throw new AssertionError("no " + name + " cookie: " + r.headers().map());
    }
}
