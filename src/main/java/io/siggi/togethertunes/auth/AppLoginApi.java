package io.siggi.togethertunes.auth;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.http.Request;
import io.siggi.togethertunes.http.Response;
import io.siggi.togethertunes.http.Router;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * The app login over HTTP ({@code docs/auth.md#app-login}, {@code docs/api.md}), on top of {@link AppLogin}.
 *
 * <ul>
 *   <li>{@code GET /api/server-info} (anyone, no auth) → {@code {"name", "version", "apiVersion",
 *       "publicBaseUrl", "iconUrl", "appLogin": {"authorize", "token", "deviceAuthorization", "scheme",
 *       "tokenIdleSeconds"}}}.</li>
 *   <li>{@code GET /api/oauth/authorize-check?<the /authorize query>} (anyone) → {@code {"clientId",
 *       "deviceName", "redirectUri", "signedIn", "account"?}}: the {@code /authorize} view's check of
 *       the request ({@link AppLogin#validate}; an invalid one is a {@code 400} with the problem's code,
 *       and the view shows an error page, never redirecting). {@code signedIn}: the request has a
 *       user's cookie session (only that can authorize); {@code account} is then the user as in
 *       {@code GET /api/me}.</li>
 *   <li>{@code POST /api/oauth/authorize} {@code {<the /authorize parameters>, "decision": "allow"|"deny"}}
 *       → {@code {"redirect"}}: the URL the consent page follows. Allow issues a code
 *       ({@code redirect_uri?code=…&state=…}), Deny gives {@code redirect_uri?error=access_denied&state=…}.
 *       A user's cookie session only: anonymous and guests {@code 401 not_authenticated}, a bearer
 *       request {@code 403 cookie_session_required}, a temporary password
 *       {@code 403 password_change_required}; the Origin rule applies as to every cookie request.
 *       An invalid request is a {@code 400} (as in the check), never a redirect.</li>
 *   <li>{@code POST /api/oauth/token} ({@code application/x-www-form-urlencoded}, or JSON)
 *       {@code grant_type=authorization_code&code&redirect_uri&client_id&code_verifier} →
 *       {@code {"access_token", "token_type": "Bearer", "expires_in", "user"}} ({@code user} as in
 *       {@code GET /api/me}, {@code expires_in} the sliding lifetime in seconds) with
 *       {@code Cache-Control: no-store}. Errors in OAuth's shape {@code {"error", "error_description"}}:
 *       {@code 400 invalid_request}, {@code invalid_grant}, {@code unsupported_grant_type},
 *       {@code 401 invalid_client}. No Origin needed (no cookies are involved). Audited as
 *       {@value AppLogin#AUDIT_AUTHORIZED} ({@code device}, {@code flow: "code"}). With
 *       {@code grant_type=}{@value DeviceLogin#GRANT_TYPE}{@code &device_code&client_id}: the device
 *       code poll ({@link DeviceLogin#poll}: {@code authorization_pending}, {@code slow_down},
 *       {@code access_denied}, {@code expired_token}, or the same token response, audited with
 *       {@code flow: "device"}).</li>
 *   <li>{@code POST /api/oauth/device} (form or JSON) {@code client_id&device_name} →
 *       {@code {"device_code", "user_code", "verification_uri", "verification_uri_complete",
 *       "expires_in", "interval"}} (RFC 8628 §3.2), OAuth errors as the token endpoint's.</li>
 *   <li>{@code POST /api/oauth/device/lookup} {@code {"user_code"}} → {@code {"userCode", "deviceName"}}:
 *       the {@code /link} page's check of an entered code; {@code POST /api/oauth/device/approve}
 *       {@code {"user_code", "decision": "allow"|"deny"}} → {@code {"userCode", "deviceName",
 *       "decision"}}. Both a user's cookie session only (as the authorize POST); an unknown, expired or
 *       decided code is {@code 404 invalid_user_code} and counts as a wrong try; after
 *       {@value DeviceLogin#MAX_WRONG} wrong tries per user or per IP in 10 minutes
 *       {@code 429 rate_limited} with {@code Retry-After}.</li>
 * </ul>
 */
public final class AppLoginApi {
    /** The API version {@code /api/server-info} reports. */
    public static final int API_VERSION = 1;
    /** The largest token request body. */
    static final int TOKEN_BODY_MAX = 16 * 1024;
    /** The site logo, the server's icon. */
    static final String ICON_PATH = "/img/logo128.png";

    private final AppLogin appLogin;
    private final Accounts accounts;
    private final MeApi me;
    private final String publicBaseUrl;
    private final String version;

    record DeviceBody(String user_code, String decision) {
    }

    record AuthorizeBody(String response_type, String client_id, String redirect_uri, String code_challenge,
                         String code_challenge_method, String state, String device_name, String decision) {
    }

    /**
     * @param me            builds the token response's {@code user} (the {@code GET /api/me} shape)
     * @param publicBaseUrl {@code http.publicBaseUrl}
     * @param version       the server version {@code /api/server-info} reports
     */
    public AppLoginApi(AppLogin appLogin, Accounts accounts, MeApi me, String publicBaseUrl, String version) {
        this.appLogin = Objects.requireNonNull(appLogin);
        this.accounts = Objects.requireNonNull(accounts);
        this.me = Objects.requireNonNull(me);
        String base = Objects.requireNonNull(publicBaseUrl);
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.publicBaseUrl = base;
        this.version = Objects.requireNonNull(version);
    }

    public void register(Router router) {
        router.get("/api/server-info", this::serverInfo);
        router.get("/api/oauth/authorize-check", this::authorizeCheck);
        router.post("/api/oauth/authorize", this::authorize);
        router.post("/api/oauth/token", this::token);
        router.post("/api/oauth/device", this::device);
        router.post("/api/oauth/device/lookup", this::deviceLookup);
        router.post("/api/oauth/device/approve", this::deviceApprove);
    }

    private void serverInfo(Request request, Response response) throws Exception {
        Map<String, Object> login = new LinkedHashMap<>();
        login.put("authorize", publicBaseUrl + "/authorize");
        login.put("token", publicBaseUrl + "/api/oauth/token");
        login.put("deviceAuthorization", publicBaseUrl + "/api/oauth/device");
        login.put("scheme", AppLogin.APP_SCHEME);
        login.put("tokenIdleSeconds", Sessions.LIFETIME_MS / 1000);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", "TogetherTunes");
        out.put("version", version);
        out.put("apiVersion", API_VERSION);
        out.put("publicBaseUrl", publicBaseUrl);
        out.put("iconUrl", publicBaseUrl + ICON_PATH);
        out.put("appLogin", login);
        response.header("Cache-Control", "no-cache");
        response.json(out);
    }

    private void authorizeCheck(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        AppLogin.AuthorizeRequest req = AppLogin.validate(request.query());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clientId", req.clientId());
        out.put("deviceName", req.deviceName());
        out.put("redirectUri", req.redirectUri());
        Actor actor = ActorResolver.actor(request);
        boolean signedIn = actor instanceof Actor.User user && user.via() == Actor.Via.COOKIE;
        out.put("signedIn", signedIn);
        if (signedIn) {
            out.put("account", me.me(actor));
        }
        response.json(out);
    }

    private void authorize(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        AuthorizeBody body = request.readJson(AuthorizeBody.class);
        Map<String, String> params = new HashMap<>();
        put(params, "response_type", body.response_type());
        put(params, "client_id", body.client_id());
        put(params, "redirect_uri", body.redirect_uri());
        put(params, "code_challenge", body.code_challenge());
        put(params, "code_challenge_method", body.code_challenge_method());
        put(params, "state", body.state());
        put(params, "device_name", body.device_name());
        AppLogin.AuthorizeRequest req = AppLogin.validate(params);
        Actor.User user = cookieUser(request);
        String decision = body.decision();
        String redirect;
        if ("allow".equals(decision)) {
            String code = appLogin.issue(user.userId(), req);
            redirect = redirect(req, "code=" + encode(code));
        } else if ("deny".equals(decision)) {
            redirect = redirect(req, "error=access_denied");
        } else {
            throw new HttpError(400, "invalid_decision", "decision must be \"allow\" or \"deny\"");
        }
        response.json(Map.of("redirect", redirect));
    }

    /**
     * The request's user if it is a user's cookie session that may authorize apps: anonymous and guests
     * {@code 401 not_authenticated}, a bearer request {@code 403 cookie_session_required}, a temporary
     * password {@code 403 password_change_required}.
     */
    private Actor.User cookieUser(Request request) throws Exception {
        Actor actor = ActorResolver.actor(request);
        if (!(actor instanceof Actor.User user)) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        if (user.via() != Actor.Via.COOKIE) {
            throw new HttpError(403, "cookie_session_required", "Apps are authorized in the browser");
        }
        Accounts.Account account = accounts.findEnabled(user.userId());
        if (account == null) {
            throw new HttpError(401, "not_authenticated", "Log in first");
        }
        if (account.mustChangePassword()) {
            throw new HttpError(403, "password_change_required", "Choose a new password first");
        }
        return user;
    }

    private void device(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        response.header("Pragma", "no-cache");
        try {
            Map<String, String> params = tokenParams(request);
            String deviceName;
            try {
                deviceName = AppLogin.cleanDeviceName(params.get("device_name"));
            } catch (HttpError e) {
                throw new AppLogin.OAuthError(400, "invalid_request", e.getMessage());
            }
            DeviceLogin.Issued issued = appLogin.device().issue(params.get("client_id"), deviceName);
            String link = publicBaseUrl + "/link";
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("device_code", issued.deviceCode());
            out.put("user_code", issued.userCode());
            out.put("verification_uri", link);
            out.put("verification_uri_complete", link + "?code=" + encode(issued.userCode()));
            out.put("expires_in", issued.expiresInSeconds());
            out.put("interval", issued.intervalSeconds());
            response.json(out);
        } catch (AppLogin.OAuthError e) {
            oauthError(response, e);
        }
    }

    private void deviceLookup(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        DeviceBody body = request.readJson(DeviceBody.class);
        Actor.User user = cookieUser(request);
        DeviceLogin device = appLogin.device();
        device.checkTries(user.userId(), request.clientIp());
        DeviceLogin.Pending pending = device.lookup(body.user_code());
        if (pending == null) {
            device.wrongTry(user.userId(), request.clientIp());
            throw invalidUserCode();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userCode", pending.userCode());
        out.put("deviceName", pending.deviceName());
        response.json(out);
    }

    private void deviceApprove(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        DeviceBody body = request.readJson(DeviceBody.class);
        Actor.User user = cookieUser(request);
        String decision = body.decision();
        if (!"allow".equals(decision) && !"deny".equals(decision)) {
            throw new HttpError(400, "invalid_decision", "decision must be \"allow\" or \"deny\"");
        }
        DeviceLogin device = appLogin.device();
        device.checkTries(user.userId(), request.clientIp());
        DeviceLogin.Pending pending = device.decide(body.user_code(), user.userId(), decision.equals("allow"));
        if (pending == null) {
            device.wrongTry(user.userId(), request.clientIp());
            throw invalidUserCode();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userCode", pending.userCode());
        out.put("deviceName", pending.deviceName());
        out.put("decision", decision);
        response.json(out);
    }

    private static HttpError invalidUserCode() {
        return new HttpError(404, "invalid_user_code", "This code is wrong or has expired");
    }

    private static void put(Map<String, String> params, String name, String value) {
        if (value != null) {
            params.put(name, value);
        }
    }

    /** {@code redirect_uri?<first>&state=…} (the allowed redirects have no query of their own). */
    static String redirect(AppLogin.AuthorizeRequest req, String first) {
        return req.redirectUri() + "?" + first + (req.state() == null ? "" : "&state=" + encode(req.state()));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void token(Request request, Response response) throws Exception {
        response.header("Cache-Control", "no-store");
        response.header("Pragma", "no-cache");
        try {
            Map<String, String> params = tokenParams(request);
            String grantType = params.get("grant_type");
            if (grantType == null || grantType.isEmpty()) {
                throw new AppLogin.OAuthError(400, "invalid_request", "grant_type is required");
            }
            AppLogin.Exchanged done;
            String flow;
            if (grantType.equals("authorization_code")) {
                done = appLogin.exchange(params.get("code"), params.get("redirect_uri"), params.get("client_id"),
                        params.get("code_verifier"), request.header("User-Agent"), request.clientIp());
                flow = "code";
            } else if (grantType.equals(DeviceLogin.GRANT_TYPE)) {
                done = appLogin.device().poll(params.get("device_code"), params.get("client_id"),
                        request.header("User-Agent"), request.clientIp());
                flow = "device";
            } else {
                throw new AppLogin.OAuthError(400, "unsupported_grant_type", "Unsupported grant_type");
            }
            accounts.audit(done.userId(), request.clientIp(), AppLogin.AUDIT_AUTHORIZED, done.session().sessionId(),
                    Map.of("device", done.deviceName(), "flow", flow));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("access_token", done.session().token());
            out.put("token_type", "Bearer");
            out.put("expires_in", Sessions.LIFETIME_MS / 1000);
            out.put("user", me.me(new Actor.User(done.userId(), done.session().sessionId(), Actor.Via.BEARER)));
            response.json(out);
        } catch (AppLogin.OAuthError e) {
            oauthError(response, e);
        }
    }

    private static void oauthError(Response response, AppLogin.OAuthError e) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", e.error());
        if (e.getMessage() != null) {
            out.put("error_description", e.getMessage());
        }
        response.json(e.status(), out);
    }

    /** The token request's parameters, from a form or a JSON object body. */
    private static Map<String, String> tokenParams(Request request) throws IOException, AppLogin.OAuthError {
        String contentType = request.header("Content-Type");
        String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (request.contentLength() > TOKEN_BODY_MAX) {
            throw new AppLogin.OAuthError(400, "invalid_request", "The request body is too large");
        }
        // SiggiHTTP reads a POSTed form itself (postData); anything else is still in the body.
        String text = mediaType.equals("application/x-www-form-urlencoded") ? request.raw().postData() : null;
        if (text == null) {
            byte[] bytes = request.body().readNBytes(TOKEN_BODY_MAX + 1);
            if (bytes.length > TOKEN_BODY_MAX) {
                throw new AppLogin.OAuthError(400, "invalid_request", "The request body is too large");
            }
            text = new String(bytes, StandardCharsets.UTF_8);
        }
        if (text.length() > TOKEN_BODY_MAX) {
            throw new AppLogin.OAuthError(400, "invalid_request", "The request body is too large");
        }
        Map<String, String> params = new HashMap<>();
        if (mediaType.equals("application/x-www-form-urlencoded")) {
            for (String pair : text.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name;
                String value;
                try {
                    name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                    value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    throw new AppLogin.OAuthError(400, "invalid_request", "The form body is malformed");
                }
                // RFC 6749 §3.2: parameters must not repeat.
                if (params.put(name, value) != null) {
                    throw new AppLogin.OAuthError(400, "invalid_request", "Repeated parameter " + name);
                }
            }
            return params;
        }
        if (mediaType.equals("application/json")) {
            JsonObject object;
            try {
                JsonElement parsed = JsonParser.parseString(text);
                if (!parsed.isJsonObject()) {
                    throw new AppLogin.OAuthError(400, "invalid_request", "The JSON body must be an object");
                }
                object = parsed.getAsJsonObject();
            } catch (RuntimeException e) {
                throw new AppLogin.OAuthError(400, "invalid_request", "The JSON body is malformed");
            }
            for (Map.Entry<String, JsonElement> e : object.entrySet()) {
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                    params.put(e.getKey(), v.getAsString());
                } else if (!v.isJsonNull()) {
                    throw new AppLogin.OAuthError(400, "invalid_request", e.getKey() + " must be a string");
                }
            }
            return params;
        }
        throw new AppLogin.OAuthError(400, "invalid_request",
                "Send the parameters as application/x-www-form-urlencoded (or application/json)");
    }
}
