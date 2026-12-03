package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The remaining screens of the new UI (docs/ui.md#existing-features-in-the-new-ui): runs the unit tests
 * of the DOM-free preferences store and invite rules ({@code prefs.test.mjs}, {@code invites.test.mjs})
 * against the compiled modules, and checks that the views use them: the user settings' tabs
 * (preferences, account, sessions with API tokens, invites), debug mode's "Send diagnostics" at the top
 * of the page, Manage Room's outputs and bans, Next episode in the frame and the show → season → episode
 * view.
 */
class SettingsJsTest {
    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }

    private static void assertPure(String path) throws Exception {
        String js = read(path).replaceAll("(?m)^\\s*(//|/?\\*).*$", "");
        for (String s : List.of("document.", "window.", "location.", "fetch(", "history.", "navigator.")) {
            assertFalse(js.contains(s), path + ": " + s);
        }
    }

    @Test
    void prefsUnitTestsPass() throws Exception {
        NodeTests.run("prefs.test.mjs", Map.of("PREFS_JS", "web/js/prefs.js"));
    }

    @Test
    void themeUnitTestsPass() throws Exception {
        NodeTests.run("theme.test.mjs", Map.of("THEME_JS", "web/js/theme.js"));
    }

    /**
     * The Appearance preference: a select in Preferences, applied by the frame, mirrored for
     * index.html's head script (which runs before the stylesheet), and main.css's dark-scheme
     * rules follow {@code data-theme}.
     */
    @Test
    void appearanceFollowsThePreference() throws Exception {
        String html = NodeTests.view("view-account");
        assertTrue(html.contains("id=\"pref-theme\""));
        assertTrue(read("web/js/account.js").contains("THEME_OPTIONS"));
        String frame = read("web/js/frame.js");
        assertTrue(frame.contains("applyTheme(p.theme, true)"));
        assertTrue(frame.contains("applyTheme(\"system\", false)"));
        String index = read("web/index.html");
        int script = index.indexOf("localStorage.getItem(\"tt.theme\")");
        assertTrue(script > 0 && script < index.indexOf("/css/main.css"), "the head script runs before the stylesheet");
        String css = read("web/css/main.css");
        assertTrue(css.contains(":root[data-theme=\"light\"] {\n  color-scheme: light;"));
        assertTrue(css.contains(":root[data-theme=\"dark\"] {\n  color-scheme: dark;"));
        // Every dark-scheme block applies only without the light override, and has a forced-dark twin.
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@media \\(prefers-color-scheme: dark\\) \\{\\n([^@]*?)\\n\\}\\n")
                .matcher(css);
        int blocks = 0;
        while (m.find()) {
            blocks++;
            String body = m.group(1);
            for (String line : body.split("\n")) {
                if (line.endsWith("{") || line.endsWith(",")) {
                    assertTrue(line.trim().startsWith(":root:not([data-theme=\"light\"])"), line);
                    String twin = line.trim().replace(":root:not([data-theme=\"light\"])", ":root[data-theme=\"dark\"]");
                    assertTrue(css.contains("\n" + twin + "\n"), twin);
                }
            }
        }
        assertEquals(8, blocks); // links, outputs, classify prompt, modal box, modal danger button, drop uploads, avatar letters,
        // missing covers
    }

    @Test
    void invitesUnitTestsPass() throws Exception {
        NodeTests.run("invites.test.mjs", Map.of("INVITES_JS", "web/js/invites.js"));
    }

    @Test
    void importTokensUnitTestsPass() throws Exception {
        NodeTests.run("importtokens.test.mjs", Map.of("IMPORT_TOKENS_JS", "web/js/importtokens.js"));
    }

    @Test
    void theRulesArePureLogic() throws Exception {
        assertPure("web/js/prefs.js");
        assertPure("web/js/invites.js");
        assertPure("web/js/importtokens.js");
        assertPure("web/js/theme.js");
        assertPure("web/js/colour.js");
    }

    @Test
    void colourUnitTestsPass() throws Exception {
        NodeTests.run("colour.test.mjs", Map.of("COLOUR_JS", "web/js/colour.js"));
    }

    /**
     * The accent colour, heart colours and logo: the settings' fields, applied by the frame, mirrored for
     * index.html's head script (before the stylesheet), and main.css takes the accent from custom
     * properties per scheme instead of hard-coded blues.
     */
    @Test
    void accentHeartsAndLogoFollowThePreferences() throws Exception {
        String html = NodeTests.view("view-account");
        assertTrue(html.contains("id=\"pref-colours\""));
        assertTrue(html.contains("id=\"pref-logo\""));
        String account = read("web/js/account.js");
        assertTrue(account.contains("new ColourField"));
        assertTrue(account.contains("LOGO_OPTIONS"));
        String frame = read("web/js/frame.js");
        assertTrue(frame.contains("applyAppearance(p, true)"));
        assertTrue(frame.contains("applyAppearance(DEFAULT_APPEARANCE, false)"));
        String index = read("web/index.html");
        int script = index.indexOf("localStorage.getItem(\"tt.appearance\")");
        assertTrue(script > 0 && script < index.indexOf("/css/main.css"), "the head script runs before the stylesheet");
        assertTrue(index.contains("class=\"app-logo-flat\""));
        String css = read("web/css/main.css");
        for (String blue : List.of("#2a7de1;", "#2b6fd6;", "#4a90e2;", "rgba(42, 125, 225, 0.12);", "rgba(64, 140, 255, 0.45);")) {
            // Only as fallbacks of the accent properties.
            int at = -1;
            while ((at = css.indexOf(blue, at + 1)) >= 0) {
                String line = css.substring(css.lastIndexOf('\n', at) + 1, css.indexOf('\n', at)).trim();
                assertTrue(line.startsWith("--accent-") && line.contains("var(--tt-"), line);
            }
        }
        assertFalse(css.contains("color: #d81b60"), "the hearts use --heart-on");
        assertTrue(css.contains("--heart-on: var(--tt-heart-on-l, #d81b60);"));
        assertTrue(css.contains("--heart-on: var(--tt-heart-on-d, #d81b60);"));
        assertTrue(css.contains(":root[data-accent=\"custom\"] input[type=\"range\"] {\n    accent-color: var(--accent);"));
        assertTrue(css.contains(":root[data-logo=\"flat\"] .app-logo-flat {\n  display: block;"));
        assertTrue(css.contains("-webkit-mask-image: url(\"/img/logo-flat.svg\");"));
    }

    @Test
    void userSettingsHaveTheirTabs() throws Exception {
        String html = NodeTests.view("view-account");
        for (String s : List.of("href=\"#preferences\"", "href=\"#account\"", "href=\"#sessions\"", "href=\"#invites\"",
                "id=\"acct-tab-preferences\"", "id=\"acct-tab-account\"", "id=\"acct-tab-sessions\"",
                "id=\"acct-tab-invites\"", "id=\"pref-doubleClickAlone\"", "id=\"pref-webAudio\"", "id=\"pref-debug\"",
                "id=\"token-create\"", "id=\"invite-create\"", "id=\"identity-rows\"", "id=\"session-rows\"")) {
            assertTrue(html.contains(s), s);
        }
        String account = read("web/js/account.js");
        for (String s : List.of("from \"./prefsclient.js\"", "prefs.set(", "\"/api/auth/token\"", "\"/api/invites?\"",
                "\"/api/invites\"", "\"/api/invites/\"", "inviteBody(", "inviteStatusText(", "canRevoke(", "copyField(",
                "\"/api/me/sessions\"", "\"/api/me/identities\"", "canInvite(me)")) {
            assertTrue(account.contains(s), s);
        }
        // The token and the invite code are shown once and never stored in the page.
        for (String s : List.of("localStorage", "sessionStorage")) {
            assertFalse(account.contains(s), s);
        }
        String store = read("web/js/prefsclient.js");
        for (String s : List.of("\"GET\", \"/api/me/settings\"", "\"PATCH\", \"/api/me/settings\"")) {
            assertTrue(store.contains(s), s);
        }
        for (String path : List.of("web/js/session.js", "web/js/frame.js")) {
            String js = read(path);
            assertTrue(js.contains("canInvite(me)"), path);
            assertTrue(js.contains("INVITES_PAGE"), path);
        }
    }

    @Test
    void debugModeShowsSendDiagnosticsAtTheTop() throws Exception {
        String index = read("web/index.html");
        int header = index.indexOf("<header class=\"app-header\">");
        int debug = index.indexOf("id=\"app-debug\"");
        assertTrue(header >= 0 && debug > header && debug < index.indexOf("</header>"), "in the header");
        String frame = read("web/js/frame.js");
        for (String s : List.of("prefs.subscribe(", "p.debug", "prefs.load()", "prefs.reset()", "buildReport(",
                "\"/api/diagnostics\"")) {
            assertTrue(frame.contains(s), s);
        }
        // The room view no longer has its own Web Audio select or diagnostics button.
        String room = NodeTests.view("view-room");
        for (String s : List.of("id=\"room-webaudio\"", "id=\"room-diagnostics\"")) {
            assertFalse(room.contains(s), s);
        }
    }

    @Test
    void manageRoomHasOutputsBansAndLeave() throws Exception {
        String page = read("web/js/roommanage.js");
        for (String s : List.of("new OutputsPanel(element(\"outputs-root\"))", "currentRoom()", "\"/bans?\"",
                "\"Unban\"", "showMembership(", "\"Leave the room\"")) {
            assertTrue(page.contains(s), s);
        }
        // The room view keeps only the viewer URL and the quick buttons.
        String room = read("web/js/room.js");
        assertTrue(room.contains("new OutputsPanel(element(\"room-outputs\"), element(\"rv-outputs\"), false)"));
        String panel = read("web/js/outputspanel.js");
        assertTrue(panel.contains("#showManage"));
        String html = NodeTests.view("view-room-manage");
        for (String s : List.of("href=\"#outputs\"", "id=\"tab-outputs\"", "id=\"ban-table\"")) {
            assertTrue(html.contains(s), s);
        }
        String frame = read("web/js/frame.js");
        assertTrue(frame.contains("\"Membership\""));
    }

    @Test
    void nextEpisodeAndShows() throws Exception {
        String frame = read("web/js/frame.js");
        for (String s : List.of("offersNextEpisode(", "\"queue.nextEpisode\"", "#nextEpisodeButton(")) {
            assertTrue(frame.contains(s), s);
        }
        String list = read("web/js/libview.js");
        for (String s : List.of("showOneShow(", "\"/api/library/shows?name=\"", "seasonLabel(", "\"/shows?show=\"",
                "season-row", "loadFailed(", "\"Try again\"")) {
            assertTrue(list.contains(s), s);
        }
    }
}
