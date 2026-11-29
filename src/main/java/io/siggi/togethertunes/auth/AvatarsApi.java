package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Profile pictures over HTTP ({@code docs/api.md#profile-pictures}, {@link Avatars}):
 *
 * <ul>
 *   <li>{@code PUT /api/me/avatar}: the body is the cropped square as PNG (at most
 *       {@link Avatars#MAX_BYTES}, else {@code 413}) → {@code 200 {"avatarUrl"}}; {@code 422 bad_image},
 *       {@code 422 not_square}. Signed-in users only ({@code 401} for guests and anonymous visitors).
 *       Audited {@value #AUDIT_CHANGED} (no image in it).</li>
 *   <li>{@code DELETE /api/me/avatar} → {@code 204} (audited {@value #AUDIT_CHANGED} with
 *       {@code removed: true} when there was one).</li>
 *   <li>{@code PUT /api/admin/users/{id}/avatar} ({@code admin.users}): as {@code PUT /api/me/avatar}
 *       for that user; audited {@value #AUDIT_CHANGED} with the admin as actor and the user as target;
 *       {@code 404 user_not_found}.</li>
 *   <li>{@code DELETE /api/admin/users/{id}/avatar} ({@code admin.users}) → {@code 204}, audited
 *       {@value #AUDIT_REMOVED} when there was one; {@code 404 user_not_found}.</li>
 *   <li>{@code GET}/{@code HEAD /avatars/{userId}.jpg[?v=<version>]}: the picture, to anyone (it shows
 *       beside the person's name), {@code image/jpeg}, {@code nosniff}; cached for good when {@code v} is
 *       the current version, else {@code no-cache}; {@code 404} without one.</li>
 * </ul>
 */
public final class AvatarsApi {
    /** {@code audit_log} action of a user changing (or removing) their own picture, or an admin changing someone's. */
    public static final String AUDIT_CHANGED = "user.avatar_changed";
    /** {@code audit_log} action of an admin removing someone's picture. */
    public static final String AUDIT_REMOVED = "user.avatar_removed";

    private static final String IMMUTABLE = "public, max-age=31536000, immutable";

    private final Avatars avatars;
    private final Accounts accounts;
    private final Permissions permissions;

    public AvatarsApi(Avatars avatars, Accounts accounts, Permissions permissions) {
        this.avatars = Objects.requireNonNull(avatars);
        this.accounts = Objects.requireNonNull(accounts);
        this.permissions = Objects.requireNonNull(permissions);
    }

    public Avatars avatars() {
        return avatars;
    }

    public void register(Router router) {
        router.put("/api/me/avatar", this::upload);
        router.delete("/api/me/avatar", this::removeOwn);
        router.put("/api/admin/users/{id}/avatar", this::uploadAsAdmin, permissions.hook(Permission.ADMIN_USERS));
        router.delete("/api/admin/users/{id}/avatar", this::removeAsAdmin, permissions.hook(Permission.ADMIN_USERS));
        router.get("/avatars/{file}", this::serve);
    }

    private static Actor.User user(Request request) throws java.sql.SQLException {
        if (ActorResolver.actor(request) instanceof Actor.User user) {
            return user;
        }
        throw new HttpError(401, "not_authenticated", "Log in to set a profile picture");
    }

    private void upload(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        store(request, response, user.userId(), user.userId());
    }

    private void uploadAsAdmin(Request request, Response response) throws Exception {
        Actor.User admin = (Actor.User) ActorResolver.actor(request); // the permission hook let only users through
        store(request, response, admin.userId(), existingUser(request));
    }

    /**
     * The shared upload: the body (the cropped square as PNG) becomes {@code userId}'s picture, audited
     * {@value #AUDIT_CHANGED} by {@code actorId} (never the image); answers {@code {"avatarUrl"}}.
     */
    private void store(Request request, Response response, String actorId, String userId) throws Exception {
        Path upload = avatars.newUploadFile();
        String url;
        try {
            try (OutputStream out = Files.newOutputStream(upload)) {
                request.copyBody(out, Avatars.MAX_BYTES);
            }
            url = avatars.store(userId, upload);
        } finally {
            Files.deleteIfExists(upload);
        }
        accounts.audit(actorId, request.clientIp(), AUDIT_CHANGED, userId, Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("avatarUrl", url);
        response.header("Cache-Control", "no-store");
        response.json(out);
    }

    /** The {@code {id}} path parameter, when it names a user; {@code 404 user_not_found} otherwise. */
    private String existingUser(Request request) throws Exception {
        String id = request.pathParam("id");
        if (!UuidV7.isValid(id) || !avatars.userExists(id)) {
            throw new HttpError(404, "user_not_found", "No such user");
        }
        return id;
    }

    private void removeOwn(Request request, Response response) throws Exception {
        Actor.User user = user(request);
        if (avatars.remove(user.userId())) {
            accounts.audit(user.userId(), request.clientIp(), AUDIT_CHANGED, user.userId(), Map.of("removed", true));
        }
        response.empty(204);
    }

    private void removeAsAdmin(Request request, Response response) throws Exception {
        Actor.User admin = (Actor.User) ActorResolver.actor(request); // the permission hook let only users through
        String id = existingUser(request);
        if (avatars.remove(id)) {
            accounts.audit(admin.userId(), request.clientIp(), AUDIT_REMOVED, id, Map.of());
        }
        response.empty(204);
    }

    void serve(Request request, Response response) throws Exception {
        String method = request.method();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            // Not reachable through register(), but never let another method near returnFile.
            response.header("Allow", "GET, HEAD, OPTIONS");
            throw new HttpError(405, "method_not_allowed", "Method " + method + " is not allowed here");
        }
        String name = request.pathParam("file");
        if (!name.endsWith(".jpg")) {
            throw HttpError.notFound();
        }
        String userId = name.substring(0, name.length() - ".jpg".length());
        if (!UuidV7.isValid(userId)) {
            throw HttpError.notFound();
        }
        Long version = avatars.version(userId);
        Path file = version == null ? null : avatars.served(userId);
        if (file == null) {
            throw new HttpError(404, "no_avatar", "No profile picture");
        }
        String v = request.query("v");
        response.header("Cache-Control", v != null && v.equals(Long.toString(version)) ? IMMUTABLE : "no-cache");
        response.header("X-Content-Type-Options", "nosniff");
        response.raw().returnFile(file.toFile(), "image/jpeg");
    }
}
