package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A user's own sessions, {@code /api/me/sessions} ({@code docs/api.md}). Users only (a guest or
 * anonymous request gets {@code 401 not_authenticated}), and only their own sessions.
 *
 * <ul>
 *   <li>{@code GET /api/me/sessions?cursor=&limit=} → {@code {"items": [{"id", "kind",
 *       "createdAt", "lastSeenAt", "expiresAt", "userAgent"?, "app"?, "label"?, "current"}], "nextCursor"?}}: the live
 *       sessions (web logins and bearer tokens), newest first; {@code current} marks the one this
 *       request uses; an app login ({@code docs/auth.md#app-login}) has {@code "app": true} and
 *       its device name as {@code label}. {@code limit} 1..{@value Sessions#LIST_MAX}, default
 *       {@value Sessions#LIST_DEFAULT}. Absent keys are null (as everywhere, nulls are left out):
 *       no {@code nextCursor} on the last page. <b>No IP field</b> ({@code docs/auth.md#ip-address-policy}):
 *       IPs of sessions are only for {@code ip.view}, through {@code /api/admin/ip/sessions}.</li>
 *   <li>{@code DELETE /api/me/sessions/{id}} → {@code 204}; {@code 404 not_found} if the user has
 *       no such session. Revoking the current session logs this request's client out (and clears
 *       the {@code sid} cookie when it was a cookie session). Audited as
 *       {@value #AUDIT_REVOKE}.</li>
 *   <li>{@code DELETE /api/me/sessions} → {@code 200 {"revoked": n}}: revokes every session
 *       except the current one ("log out everywhere else"). Audited as
 *       {@value #AUDIT_REVOKE_OTHERS}. Import tokens go too.</li>
 * </ul>
 *
 * <p>Import tokens ({@code docs/auth.md#import-tokens}; kept in {@link Sessions}, but never listed
 * or revoked as sessions):
 * <ul>
 *   <li>{@code GET /api/me/import-tokens} → {@code {"items": [{"id", "name", "createdAt",
 *       "lastUsedAt"?}]}}, newest first. No secret, no IP.</li>
 *   <li>{@code POST /api/me/import-tokens {name}} → {@code 201 {"id", "name", "createdAt", "token"}}:
 *       the secret is in this answer only. {@code 400 invalid_name}, {@code 409 too_many_tokens}
 *       (at most {@value Sessions#IMPORT_TOKENS_MAX}). Audited as {@code token.created}.</li>
 *   <li>{@code DELETE /api/me/import-tokens/{id}} → {@code 204}; {@code 404 not_found}. Audited as
 *       {@code token.revoked}.</li>
 * </ul>
 */
public final class SessionsApi {
    /** {@code audit_log} action of a session revoked by its owner. */
    public static final String AUDIT_REVOKE = "auth.session_revoked";
    /** {@code audit_log} action of "log out everywhere else". */
    public static final String AUDIT_REVOKE_OTHERS = "auth.sessions_revoked";

    private final Sessions sessions;
    private final Accounts accounts;
    private final boolean secureCookies;

    /**
     * @param secureCookies whether the cleared {@code sid} cookie carries {@code Secure} (as in
     *                      {@link AuthApi})
     */
    public SessionsApi(Sessions sessions, Accounts accounts, boolean secureCookies) {
        this.sessions = Objects.requireNonNull(sessions);
        this.accounts = Objects.requireNonNull(accounts);
        this.secureCookies = secureCookies;
    }

    public void register(Router router) {
        router.get("/api/me/sessions", this::list);
        router.delete("/api/me/sessions", this::revokeOthers);
        router.delete("/api/me/sessions/{id}", this::revoke);
        router.get("/api/me/import-tokens", this::listImportTokens);
        router.post("/api/me/import-tokens", this::createImportToken);
        router.delete("/api/me/import-tokens/{id}", this::revokeImportToken);
    }

    record CreateImportToken(String name) {
    }

    private static Map<String, Object> importToken(Sessions.ImportTokenView t) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", t.id());
        item.put("name", t.name());
        item.put("createdAt", t.createdAt());
        item.put("lastUsedAt", t.lastUsedAt());
        return item;
    }

    private void listImportTokens(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Sessions.ImportTokenView t : sessions.importTokens(user.userId())) {
            items.add(importToken(t));
        }
        response.header("Cache-Control", "no-store");
        response.json(Map.of("items", items));
    }

    private void createImportToken(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        CreateImportToken body = request.readJson(CreateImportToken.class);
        Sessions.CreatedImportToken created = sessions.createImportToken(user.userId(),
                body == null ? null : body.name(), request.clientIp());
        Map<String, Object> out = importToken(created.view());
        out.put("token", created.token());
        response.header("Cache-Control", "no-store");
        response.json(201, out);
    }

    private void revokeImportToken(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        if (!sessions.revokeImportToken(user.userId(), request.pathParam("id"), request.clientIp())) {
            throw new HttpError(404, "not_found", "No such token");
        }
        response.header("Cache-Control", "no-store");
        response.empty(204);
    }

    private static Actor.User user(Request request) throws Exception {
        if (ActorResolver.actor(request) instanceof Actor.User user) {
            return user;
        }
        throw new HttpError(401, "not_authenticated", "Log in first");
    }

    private void list(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        int limit = Sessions.LIST_DEFAULT;
        String limitParam = request.query("limit");
        if (limitParam != null) {
            try {
                limit = Integer.parseInt(limitParam);
            } catch (NumberFormatException e) {
                limit = -1;
            }
            if (limit < 1 || limit > Sessions.LIST_MAX) {
                throw new HttpError(400, "invalid_limit", "limit must be 1.." + Sessions.LIST_MAX);
            }
        }
        String cursor = request.query("cursor");
        if (cursor != null && cursor.isEmpty()) {
            cursor = null;
        }
        Sessions.Page page = sessions.list(user.userId(), cursor, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Sessions.SessionView s : page.items()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.id());
            item.put("kind", s.kind());
            item.put("createdAt", s.createdAt());
            item.put("lastSeenAt", s.lastSeenAt());
            item.put("expiresAt", s.expiresAt());
            item.put("userAgent", s.userAgent());
            if (s.app()) {
                // An app login (docs/auth.md#app-login): Settings -> Sessions shows "App: <label>".
                item.put("app", true);
                item.put("label", s.label());
            }
            item.put("current", s.id().equals(user.sessionId()));
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", page.nextCursor());
        response.header("Cache-Control", "no-store");
        response.json(out);
    }

    private void revoke(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        String id = request.pathParam("id");
        if (!sessions.revoke(user.userId(), id)) {
            throw new HttpError(404, "not_found", "No such session");
        }
        accounts.audit(user.userId(), request.clientIp(), AUDIT_REVOKE, id,
                Map.of("current", id.equals(user.sessionId())));
        if (id.equals(user.sessionId()) && user.via() == Actor.Via.COOKIE) {
            response.setCookie(Sessions.cookie("", 0, secureCookies));
        }
        response.header("Cache-Control", "no-store");
        response.empty(204);
    }

    private void revokeOthers(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        int revoked = sessions.revokeOthers(user.userId(), user.sessionId());
        accounts.audit(user.userId(), request.clientIp(), AUDIT_REVOKE_OTHERS, user.userId(),
                Map.of("revoked", revoked));
        response.header("Cache-Control", "no-store");
        response.json(Map.of("revoked", revoked));
    }
}
