package io.siggi.togethertunes.auth;

import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Naming a device ({@code docs/api.md}, {@link UserDevices}; {@code docs/ui.md} "Play on several
 * devices").
 *
 * <ul>
 *   <li>{@code PUT /api/me/devices/{deviceId}} {@code {"name"}} → {@code 200}
 *       {@code {"deviceId", "name"?}}: names the caller's device ({@code deviceId}: 8 to 64 of
 *       {@code A-Z a-z 0-9 _ -}, as sent with the WebSocket {@code join}); {@code ""} or
 *       {@code null} resets it ({@code name} is left out then). The name is 1 to {@value UserDevices#NAME_MAX}
 *       characters, cleaned like a display name. Every open window of the user gets a fresh
 *       {@code devices} message. Errors: {@code 400 invalid_device_id}, {@code 400 invalid_name}.</li>
 * </ul>
 * Users only: guests and anonymous callers get {@code 401 not_authenticated}. The Origin rule
 * applies (as to every write). {@code Cache-Control: no-store}.
 */
public final class UserDevicesApi {
    private static final Pattern DEVICE_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    /** Told after a device was renamed ({@code name} {@code null}: reset). */
    @FunctionalInterface
    public interface Renamed {
        void renamed(String userId, String deviceId, String name);
    }

    private final UserDevices devices;
    private final Renamed renamed;

    record RenameRequest(String name) {
    }

    public UserDevicesApi(UserDevices devices, Renamed renamed) {
        this.devices = Objects.requireNonNull(devices);
        this.renamed = renamed == null ? (u, d, n) -> { } : renamed;
    }

    public void register(Router router) {
        router.put("/api/me/devices/{deviceId}", this::rename);
    }

    private void rename(Request request, Response response) throws Exception {
        if (!(ActorResolver.actor(request) instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        String deviceId = request.pathParam("deviceId");
        if (deviceId == null || !DEVICE_ID.matcher(deviceId).matches()) {
            throw new HttpError(400, "invalid_device_id", "deviceId must be 8 to 64 letters, digits, _ or -");
        }
        RenameRequest body = request.readJson(RenameRequest.class);
        String name = UserDevices.cleanName(body == null ? null : body.name());
        devices.rename(user.userId(), deviceId, name);
        renamed.renamed(user.userId(), deviceId, name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deviceId", deviceId);
        if (name != null) {
            out.put("name", name);
        }
        response.header("Cache-Control", "no-store");
        response.json(out);
    }
}
