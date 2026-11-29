package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Deleting accounts in the page ({@code docs/auth.md#deleting-an-account}): runs
 * {@code src/test/resources/web-tests/accountdelete.test.mjs} against the compiled
 * {@code web/js/accountdelete.js} (the confirm modals' texts, checks and request body), and checks
 * that Settings → Account and Admin → Users use it.
 */
class AccountDeleteJsTest {
    private static String js(String name) throws Exception {
        return Files.readString(NodeTests.resource("web/js/" + name), StandardCharsets.UTF_8);
    }

    @Test
    void unitTestsPass() throws Exception {
        NodeTests.run("accountdelete.test.mjs", Map.of("ACCOUNTDELETE_JS", "web/js/accountdelete.js"));
    }

    @Test
    void bothPagesDeleteThroughTheModule() throws Exception {
        String account = js("account.js");
        assertTrue(account.contains("./accountdelete.js"));
        assertTrue(account.contains("\"DELETE\", \"/api/me\""));
        String admin = js("admin.js");
        assertTrue(admin.contains("./accountdelete.js"));
        assertTrue(admin.contains("\"DELETE\", userPath"));
        // Purging (docs/auth.md#purging-a-deleted-user): the deleted-users listing, Purge… and Delete and purge.
        assertTrue(admin.contains("&deleted=true"));
        assertTrue(admin.contains("\"/purge\""));
        assertTrue(admin.contains("PURGE_TEXT"));
        assertTrue(admin.contains("deleteAndPurgeText"));
    }
}
