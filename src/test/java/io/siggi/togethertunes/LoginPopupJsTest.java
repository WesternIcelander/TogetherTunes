package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Login without reload (docs/ui.md#login-pages): runs the unit tests of the provider and popup
 * helpers ({@code src/test/resources/web-tests/providers.test.mjs}) against the compiled
 * {@code web/js/providers.js}, of the login flow's rules ({@code loginflow.test.mjs} against the login
 * project's {@code web/js/login/loginflow.js}) and of the guest merge ({@code guestmerge.test.mjs}),
 * and checks the wiring: the login pages are standalone documents whose logins end as a full page
 * (on to {@code next}) or, in the app's popup, report to the opener (same origin) and close; the shell
 * opens Log in and Register links in that popup from the click (blocked: the page in this window) and
 * re-identifies the frame and the room socket when a popup reports; logout still reloads.
 */
class LoginPopupJsTest {
    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }

    private static void assertContains(String text, List<String> parts) {
        for (String s : parts) {
            assertTrue(text.contains(s), s);
        }
    }

    @Test
    void providerUnitTestsPass() throws Exception {
        NodeTests.run("providers.test.mjs", Map.of("PROVIDERS_JS", "web/js/providers.js"));
    }

    @Test
    void loginFlowUnitTestsPass() throws Exception {
        NodeTests.run("loginflow.test.mjs", Map.of("LOGINFLOW_JS", "web/js/login/loginflow.js"));
    }

    @Test
    void guestMergeUnitTestsPass() throws Exception {
        NodeTests.run("guestmerge.test.mjs", Map.of("GUESTMERGE_JS", "web/js/guestmerge.js"));
    }

    @Test
    void linkifyUnitTestsPass() throws Exception {
        NodeTests.run("linkify.test.mjs", Map.of("LINKIFY_JS", "web/js/linkify.js"));
    }

    /**
     * The admin's login / register messages (docs/auth.md#login-and-registration-messages): shown as
     * text with only http(s) links, never parsed as HTML, line breaks kept by the style.
     */
    @Test
    void adminMessagesAreShownAsText() throws Exception {
        String linkify = read("web/js/linkify.js").replaceAll("(?m)^\\s*(//|/?\\*).*$", "");
        for (String s : List.of("document.", "window.", "location.", "innerHTML", "fetch(")) {
            assertFalse(linkify.contains(s), s);
        }
        for (String file : List.of("web/js/login/auth/page.js", "web/js/login/auth/login.js",
                "web/js/login/auth/register.js")) {
            String js = read(file);
            for (String s : List.of("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write")) {
                assertFalse(js.contains(s), file + ": " + s);
            }
        }
        assertContains(read("web/js/login/auth/page.js"), List.of("export function showMessage(",
                "document.createTextNode(part.text)", "linkParts("));
        assertContains(read("web/js/login/auth/login.js"),
                List.of("showMessage(element(\"login-message\"), result.loginMessage)"));
        assertContains(read("web/js/login/auth/register.js"), List.of("\"/api/auth/providers\"",
                "showMessage(element(\"register-message\"), r.registerMessage)"));
        assertTrue(read("web/login.html").contains("<p id=\"login-message\" class=\"admin-message\" hidden>"));
        assertTrue(read("web/register.html").contains("<p id=\"register-message\" class=\"admin-message\" hidden>"));
        String css = read("web/css/main.css");
        assertTrue(css.matches("(?s).*\\.admin-message \\{[^}]*white-space: pre-line;.*"), "pre-line");
        assertContains(read("web/js/admin.js"), List.of("case \"text\":"));
    }

    @Test
    void providerHelpersArePureLogic() throws Exception {
        String js = read("web/js/providers.js").replaceAll("(?m)^\\s*(//|/?\\*).*$", "");
        for (String s : List.of("document.", "window.", "location.", "fetch(", "history.")) {
            assertFalse(js.contains(s), s);
        }
    }

    @Test
    void loginPagesEndInThePopupOrAsAFullPage() throws Exception {
        String page = read("web/js/login/auth/page.js");
        assertContains(page, List.of("opener.postMessage(msg, location.origin)", "new BroadcastChannel(LOGIN_CHANNEL)",
                "window.close()", "location.assign(next)", "offerGuestMerge()", "merge-prompt", "mergeGuest()",
                "afterLogin(mustChangePassword, next, popup)"));
        assertFalse(page.contains("\"*\""), "never posts to any origin");
        assertFalse(page.contains("window.confirm("), "the guest merge is asked in the page");
        assertContains(read("web/js/login/auth/login.js"), List.of("finishLogin(result.user.mustChangePassword, next, popup)",
                "providerPopupUrl(p.startUrl)", "providerStartUrl(p.startUrl, next)", "pageUrl(REGISTER_PAGE, next, popup)",
                "pageUrl(SETUP_PAGE, next, popup)", "providerErrorMessage("));
        assertContains(read("web/js/login/auth/register.js"), List.of("finishLogin(false, next, popup)",
                "pageUrl(LOGIN_PAGE, next, popup)"));
        assertContains(read("web/js/login/auth/password.js"), List.of("finishLogin(false, next, popup)", "\"/api/me/password\""));
        assertContains(read("web/js/login/auth/setup.js"), List.of("finishLogin(false, next, true)", "\"/api/setup\""));
        // A provider login in the popup ends at /auth/popup-done: finished there, a failure back to the login page.
        String popup = read("web/js/login/auth/popupdone.js");
        assertContains(popup, List.of("popupResult(location.search)", "finishLogin(mustChange, \"/\", true)",
                "\"?popup=1&error=\""));

        // The app: Log in / Register links open the popup from the click, a blocked one loads the page here.
        String shell = read("web/js/shell.js");
        assertContains(shell, List.of("loginLinkTarget(a.href, location.origin,", "plainClick(click)", "openLoginPopup(login)",
                "listenForLogins(", "await identityChanged()", "this.#go(location.href, true)",
                "setIdentityHook(() => this.#identityChanged())", "this.#frame.identityChanged()", "room.reidentify()"));
        assertTrue(shell.indexOf("openLoginPopup(login)") < shell.indexOf("this.#decide(a.href, click)"),
                "login links are handled before the router's decision");
        String popupJs = read("web/js/loginpopup.js");
        assertContains(popupJs, List.of("window.open(target.popup, LOGIN_POPUP_NAME, LOGIN_POPUP_FEATURES)",
                "location.assign(target.page)", "parseLoginMessage(data, origin, location.origin)",
                "addEventListener(\"message\"", "new BroadcastChannel(LOGIN_CHANNEL)"));
        assertContains(read("web/js/providers.js"), List.of("\"popup=yes,width=520,height=700\"",
                "\"togethertunes-login\""));

        String session = read("web/js/session.js");
        assertContains(session, List.of("location.assign(\"/\")"));
        assertFalse(session.contains("mergeGuest"), "the guest merge is the login pages' job");
        assertContains(read("web/js/nav.js"), List.of("export async function identityChanged()", "setIdentityHook"));
        assertContains(read("web/js/frame.js"), List.of("identityChanged() {"));
        assertContains(read("web/js/room.js"), List.of("reidentify,", "conn.reconnect()", "\"/api/me/play-session/join\""));
        assertContains(read("web/js/roomclient.js"), List.of("reconnect() {"));
    }
}
