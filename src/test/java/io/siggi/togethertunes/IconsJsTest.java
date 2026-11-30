package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Siggi's icons and missing-cover pictures (PLAN.md, 2026-11-30): runs
 * {@code src/test/resources/web-tests/icons.test.mjs} against the compiled {@code web/js/icons.js} and
 * main.css (every icon a CSS mask with its file, the play button 2.56 times its neighbours, the covers by
 * media type and theme), and checks that the placeholder characters are gone from the buttons that now
 * show an icon.
 */
class IconsJsTest {
    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }

    @Test
    void iconsUnitTestsPass() throws Exception {
        NodeTests.run("icons.test.mjs", Map.of("ICONS_JS", "web/js/icons.js", "MAIN_CSS", "web/css/main.css",
                "ICONS_DIR", "web/img/icons"));
    }

    @Test
    void noPlaceholderCharactersLeftInTheButtons() throws Exception {
        // ⋯ ♡ ♥ × ↑ ✎ ● ○ ⏮ ⏭ ▶ ⏸ 🔊 🔇 ♫ 👥 🔍 👤 as a button's text (string literals; comments may still name them)
        Pattern glyph = Pattern.compile("\"[^\"\\n]*(⋯|♡|♥|×|✎|●|○|⏮|⏭|▶|⏸|🔊|🔇|♫|👥|🔍|👤| ↑)[^\"\\n]*\"");
        for (String file : List.of("frame.js", "room.js", "item.js", "libview.js", "searchbox.js", "filedrop.js")) {
            String js = read("web/js/" + file);
            Matcher m = glyph.matcher(js);
            boolean found = m.find();
            assertFalse(found, file + ": " + (found ? m.group() : ""));
        }
        String index = read("web/index.html");
        Matcher button = Pattern.compile("<button[^>]*>([^<]*)</button>").matcher(index);
        while (button.find()) {
            assertFalse(Pattern.compile("[⋯♡♥⏮⏭▶⏸🔊🔇]").matcher(button.group(1)).find(), button.group());
        }
        for (String id : List.of("np-heart", "np-more", "np-prev", "np-play", "np-next", "pb-prev", "pb-play", "pb-next",
                "pb-mute-big", "pb-heart", "pb-mute", "pb-menu-button")) {
            assertTrue(Pattern.compile("id=\"" + id + "\"[^>]*>\\s*<span class=\"ic ic-[a-z_]+\" aria-hidden=\"true\"></span>")
                    .matcher(index).find(), id);
        }
    }

    @Test
    void theButtonsDrawTheirIcons() throws Exception {
        String frame = read("web/js/frame.js");
        for (String s : List.of("setIcon(play, playIcon(playing))", "speakerIcon(muted)", "heartIcon(", "autoplayIcon(",
                "\"skip\", \"Skip\"", "\"delete\", \"Withdraw\"", "\"delete\", \"Remove\"", "icon(\"upvote\")",
                "\"upvote\", \"Request it", "icon(\"more\")", "coverNoneClass(", "library: \"library\"",
                "now: \"nowplaying\"", "room: \"room\"", "search: \"search\"")) {
            assertTrue(frame.contains(s), s);
        }
        assertTrue(read("web/js/room.js").contains("setIcon(edit, \"edit\")"), "guest name edit");
        assertTrue(read("web/js/filedrop.js").contains("icon(\"delete\")"), "uploads box close");
        assertTrue(read("web/js/libview.js").contains("coverNoneClass("), "library covers");
        assertTrue(read("web/js/searchbox.js").contains("coverNoneClass("), "search dropdown covers");
    }
}
