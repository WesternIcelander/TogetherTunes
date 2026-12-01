package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The playing song's title in the accent colour ({@code docs/ui.md}, Accent colour): runs
 * {@code src/test/resources/web-tests/playingmark.test.mjs} against the compiled
 * {@code web/js/playingmark.js}, and checks that the song lists tag their titles, the frame writes the
 * rule, and main.css draws song titles, the player bar's title and the play buttons in the text colour,
 * with links underlined only on hover.
 */
class PlayingMarkJsTest {
    @Test
    void playingMarkUnitTestsPass() throws Exception {
        NodeTests.run("playingmark.test.mjs", Map.of("PLAYINGMARK_JS", "web/js/playingmark.js"));
    }

    @Test
    void songListsTagTheirTitles() throws Exception {
        for (String module : List.of("frame", "libview", "searchbox", "room")) {
            assertTrue(read("web/js/" + module + ".js").contains("songTitleAttrs("), module);
        }
        String frame = read("web/js/frame.js");
        for (String s : List.of("playingCss(playingSong(", "\"playing-style\"", "{ entry: e.entryId }",
                "{ entry: c.entryId }", "this.#entryText(c.item, \"none\")")) {
            assertTrue(frame.contains(s), s);
        }
    }

    @Test
    void stylesheetColoursAndLinks() throws Exception {
        String css = read("web/css/main.css");
        assertTrue(css.contains("a.song-title:link,\na.song-title:visited,"));
        assertTrue(css.contains("a.pb-title:link,\na.pb-title:visited,"));
        assertFalse(css.contains("] button.pb-play") || css.contains("] button.m-np-play"),
                "the play buttons never take the accent");
        assertTrue(css.contains(":where(a, button.link) {\n  text-decoration: none;\n}"));
        assertTrue(css.contains("@media (hover: hover) {\n  :where(a, button.link):hover {\n    text-decoration: underline;"));
        int link = css.indexOf("\nbutton.link {\n  background: none;");
        assertTrue(link > 0);
        assertFalse(css.substring(link, css.indexOf('}', link)).contains("underline"), "button.link: no underline");
    }

    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }
}
