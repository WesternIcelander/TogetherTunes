package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The app login's consent view in the web client ({@code docs/auth.md#app-login}): runs
 * {@code src/test/resources/web-tests/applogin.test.mjs} against the compiled {@code web/js/applogin.js},
 * and checks that the view asks the server, posts the decision and follows its redirect, that the
 * device code page ({@code /link}) checks the code and posts the decision, and that Settings → Sessions
 * names app logins.
 */
class AppLoginJsTest {
    @Test
    void appLoginUnitTestsPass() throws Exception {
        NodeTests.run("applogin.test.mjs", Map.of("APPLOGIN_JS", "web/js/applogin.js"));
    }

    @Test
    void theViewAsksTheServerAndFollowsItsRedirect() throws Exception {
        // Standalone login pages (docs/ui.md#login-pages), built by the login project into /js/login/.
        String view = Files.readString(NodeTests.resource("web/js/login/auth/authorize.js"), StandardCharsets.UTF_8);
        for (String s : List.of("from \"../applogin.js\"", "authorizeCheckPath(", "\"/api/oauth/authorize\"",
                "authorizeBody(", "location.assign(r.redirect)", "withNext(LOGIN_PAGE, here)", "\"/api/auth/logout\"",
                "withNext(PASSWORD_PAGE, here)")) {
            assertTrue(view.contains(s), s);
        }
        String index = Files.readString(NodeTests.resource("web/authorize.html"), StandardCharsets.UTF_8);
        for (String id : List.of("authorize-status", "authorize-allow", "authorize-deny", "authorize-logout",
                "authorize-error", "authorize-question")) {
            assertTrue(index.contains("id=\"" + id + "\""), id);
        }
        String link = Files.readString(NodeTests.resource("web/js/login/auth/link.js"), StandardCharsets.UTF_8);
        for (String s : List.of("from \"../applogin.js\"", "withNext(LOGIN_PAGE, here)", "withNext(PASSWORD_PAGE, here)",
                "linkCodeFromSearch(location.search)",
                "\"/api/oauth/device/lookup\"", "\"/api/oauth/device/approve\"", "consentQuestion(", "linkDoneText(",
                "\"/api/auth/logout\"")) {
            assertTrue(link.contains(s), s);
        }
        String linkPage = Files.readString(NodeTests.resource("web/link.html"), StandardCharsets.UTF_8);
        for (String id : List.of("link-status", "link-form", "link-code", "link-allow", "link-deny", "link-logout",
                "link-question", "link-shown-code", "link-done")) {
            assertTrue(linkPage.contains("id=\"" + id + "\""), id);
        }
        String account = Files.readString(NodeTests.resource("web/js/account.js"), StandardCharsets.UTF_8);
        assertTrue(account.contains("sessionDevice(") && account.contains("sessionKind("), "Settings -> Sessions");
    }
}
