package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Playlist edits shown at once, checked against the order hash ({@code docs/ui.md#library-rules},
 * {@code docs/api.md#playlist-order-hash}): runs the unit tests of the DOM-free model
 * ({@code src/test/resources/web-tests/playlistedit.test.mjs}, with the server's hash test vector)
 * against the compiled {@code web/js/playlistedit.js}, and checks that the playlist view uses it.
 */
class PlaylistEditJsTest {
    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }

    @Test
    void playlistEditUnitTestsPass() throws Exception {
        NodeTests.run("playlistedit.test.mjs", Map.of("PLAYLISTEDIT_JS", "web/js/playlistedit.js"));
    }

    @Test
    void editRulesArePureLogic() throws Exception {
        String js = read("web/js/playlistedit.js").replaceAll("(?m)^\\s*(//|/?\\*).*$", "");
        for (String s : List.of("document.", "window.", "location.", "fetch(", "history.", "localStorage")) {
            assertFalse(js.contains(s), s);
        }
    }

    @Test
    void thePlaylistViewUsesThem() throws Exception {
        String list = read("web/js/libview.js");
        for (String s : List.of("new PlaylistEdits(", "expectHash", "itemIds:", "edits.matched(", "edits.replaced(",
                "edits.failed()", "\"/api/me/likes/\"", "redraw()")) {
            assertTrue(list.contains(s), s);
        }
        assertTrue(read("web/js/frame.js").contains("rememberItem("));
    }
}
