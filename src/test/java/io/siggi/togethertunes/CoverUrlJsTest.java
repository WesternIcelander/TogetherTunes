package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Cover thumbnails in the web client ({@code docs/library-and-ingest.md#cover-thumbnails}): runs
 * {@code src/test/resources/web-tests/coverurl.test.mjs} against the compiled
 * {@code web/js/coverurl.js}, and checks that the small covers use the thumbnail while Now Playing's
 * card and the system media controls keep the full cover.
 */
class CoverUrlJsTest {
    @Test
    void coverUrlUnitTestsPass() throws Exception {
        NodeTests.run("coverurl.test.mjs", Map.of("COVERURL_JS", "web/js/coverurl.js"));
    }

    @Test
    void pagesUseIt() throws Exception {
        String frame = Files.readString(NodeTests.resource("web/js/frame.js"), StandardCharsets.UTF_8);
        for (String s : List.of("from \"./coverurl.js\"", "coverSrc(item, full)", "cover(c?.item, \"cover card-cover\", true)",
                "cover(e.item, \"cover entry-cover\")", "cover(c.item, \"cover pb-cover\")", "coverSrc(c.item)")) {
            assertTrue(frame.contains(s), s);
        }
        for (String page : List.of("web/js/libview.js", "web/js/searchbox.js")) {
            String js = Files.readString(NodeTests.resource(page), StandardCharsets.UTF_8);
            assertTrue(js.contains("from \"./coverurl.js\""), page);
            assertTrue(js.contains("rowCoverFile("), page);
            assertFalse(js.contains("mediaPath(item.id, \"cover.jpg\")"), page);
        }
        // the system media controls keep the full cover
        String session = Files.readString(NodeTests.resource("web/js/mediasession.js"), StandardCharsets.UTF_8);
        assertTrue(session.contains("artworkFor(item.coverUrl"));
        assertFalse(session.contains("coverThumbUrl"));
    }
}
