package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Profile pictures in the page ({@code docs/ui.md#profile-pictures}): runs
 * {@code src/test/resources/web-tests/avatarcrop.test.mjs} against the compiled
 * {@code web/js/avatarcrop.js} (the crop modal's maths), and checks that every place that drew the
 * person icon now goes through the one helper ({@code avatar.js}), which keeps separate placeholders
 * for users without a picture and for guests; Settings → Account and Admin → Users share the picker and
 * crop modal ({@code avatarControls}).
 */
class AvatarJsTest {
    private static String js(String name) throws Exception {
        return Files.readString(NodeTests.resource("web/js/" + name), StandardCharsets.UTF_8);
    }

    @Test
    void cropUnitTestsPass() throws Exception {
        NodeTests.run("avatarcrop.test.mjs", Map.of("AVATARCROP_JS", "web/js/avatarcrop.js"));
    }

    @Test
    void theOneHelperHasBothPlaceholders() throws Exception {
        String avatar = js("avatar.js");
        for (String s : List.of("avatar avatar-none avatar-none-\" + kind", "loading", "\"lazy\"", "alt = \"\"",
                "\"error\"")) {
            assertTrue(avatar.contains(s), s);
        }
    }

    @Test
    void everyPersonIconIsTheHelper() throws Exception {
        String frame = js("frame.js");
        assertTrue(frame.contains("avatarElement(p.actor, \"person-icon\")"), "people list");
        assertTrue(frame.contains("\"m-tab-icon\")"), "Account tab");
        assertFalse(frame.contains("class: \"person-icon\""), "no hand-made person icon left");
        String session = js("session.js");
        assertTrue(session.contains("avatarElement({ kind: \"user\", id: me.id, avatarUrl: me.avatarUrl }, \"account-icon\")"),
                "header");
        assertFalse(session.contains("icon.textContent"), "no hand-made account icon left");
    }

    @Test
    void settingsOfferTheCropModal() throws Exception {
        String account = js("account.js");
        assertTrue(account.contains("setUpAvatarSection("), "Settings → Account");
        String ui = js("avatarui.js");
        assertTrue(ui.contains("path: \"/api/me/avatar\""), "Settings uploads to /api/me/avatar");
        for (String s : List.of("\"PUT\", target.path", "\"DELETE\", target.path", "image/png",
                "Change picture…", "Remove picture", "holdModal(", "pointerdown", "setPointerCapture", "keyCrop(",
                "resizeCorner(", "moveCrop(", "uploadSize(")) {
            assertTrue(ui.contains(s), s);
        }
        String css = Files.readString(NodeTests.resource("web/css/main.css"), StandardCharsets.UTF_8);
        for (String s : List.of(".avatar-img", "border-radius: 50%", "object-fit: cover", ".avatar-none", ".crop-frame",
                "touch-action: none")) {
            assertTrue(css.contains(s), s);
        }
    }

    @Test
    void adminUsersReuseTheControls() throws Exception {
        String admin = js("admin.js");
        // the same picker and crop modal (avatarControls), not a copy
        assertTrue(admin.contains("from \"./avatarui.js\""), "imports avatarui");
        assertTrue(admin.contains("avatarControls({"), "the shared controls");
        assertTrue(admin.contains("path: userPath + \"/avatar\""), "the admin route");
        assertFalse(admin.contains("holdModal("), "no crop modal of its own");
        assertFalse(admin.contains("toBlob("), "no upload of its own");
        // each row shows the picture through the one helper
        assertTrue(admin.contains("avatarElement({ kind: \"user\", id: user.id, avatarUrl: user.avatarUrl }, \"person-icon\")"),
                "row picture");
        String html = Files.readString(NodeTests.resource("web/index.html"), StandardCharsets.UTF_8);
        assertTrue(html.contains("<th><span class=\"visually-hidden\">Picture</span></th><th>Username</th>"), "table head");
    }
}
