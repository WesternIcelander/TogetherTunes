package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The in-page modal dialogs (docs/ui.md#modal-dialogs): runs
 * {@code src/test/resources/web-tests/modalcore.test.mjs} against the compiled
 * {@code web/js/modalcore.js}, and keeps the browser's blocking {@code alert()}, {@code confirm()}
 * and {@code prompt()} out of {@code web/src} (comments excepted).
 */
class ModalJsTest {
    private static final Pattern NATIVE = Pattern.compile("(?<![\\w$.])(?:window\\s*\\.\\s*)?(alert|confirm|prompt)\\s*\\(");

    @Test
    void modalCoreUnitTestsPass() throws Exception {
        NodeTests.run("modalcore.test.mjs", Map.of("MODALCORE_JS", "web/js/modalcore.js"));
    }

    /** Blanks out comments and string literals (keeping newlines), so only code is matched. */
    static String code(String ts) {
        StringBuilder out = new StringBuilder(ts.length());
        int i = 0;
        int n = ts.length();
        while (i < n) {
            char c = ts.charAt(i);
            char next = i + 1 < n ? ts.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                while (i < n && ts.charAt(i) != '\n') { out.append(' '); i++; }
            } else if (c == '/' && next == '*') {
                int end = ts.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                for (; i < end; i++) out.append(ts.charAt(i) == '\n' ? '\n' : ' ');
            } else if (c == '"' || c == '\'' || c == '`') {
                out.append(c);
                i++;
                while (i < n && ts.charAt(i) != c) {
                    if (ts.charAt(i) == '\\') { out.append(' '); i++; }
                    if (i < n) { out.append(ts.charAt(i) == '\n' ? '\n' : ' '); i++; }
                }
                if (i < n) { out.append(c); i++; }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** One line per call of a native dialog in {@code ts}. */
    static List<String> nativeDialogs(String name, String ts) {
        String code = code(ts);
        List<String> found = new ArrayList<>();
        Matcher m = NATIVE.matcher(code);
        while (m.find()) {
            int line = 1;
            for (int i = 0; i < m.start(); i++) {
                if (code.charAt(i) == '\n') line++;
            }
            found.add(name + ":" + line + ": " + m.group(1) + "()");
        }
        return found;
    }

    @Test
    void nativeDialogCheckDetectsCalls() {
        assertEquals(1, nativeDialogs("a.ts", "if (!confirm(\"Sure?\")) return;").size());
        assertEquals(1, nativeDialogs("a.ts", "window.alert(message(e));").size());
        assertEquals(1, nativeDialogs("a.ts", "const x = window . prompt (\"Name\");").size());
        assertEquals(List.of("a.ts:2: prompt()"), nativeDialogs("a.ts", "// confirm(\nprompt(\"x\")"));
        assertTrue(nativeDialogs("a.ts", """
                // Replaces alert(), confirm() and prompt().
                /* window.confirm("x") */
                const s = "confirm(";
                await confirmModal("Sure?"); await promptModal("Name"); await alertModal("x");
                obj.confirm(1); x.prompt(2); myalert(3); const t = `alert(${1})`;
                """).isEmpty());
    }

    @Test
    void webSourcesUseNoNativeDialogs() throws Exception {
        Path src = Path.of("web", "src");
        assertTrue(Files.isDirectory(src), "no " + src.toAbsolutePath());
        List<String> found = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(src)) {
            for (Path p : paths.filter(f -> f.toString().endsWith(".ts")).sorted().toList()) {
                String name = src.relativize(p).toString().replace('\\', '/');
                found.addAll(nativeDialogs(name, Files.readString(p, StandardCharsets.UTF_8)));
            }
        }
        assertFalse(found.size() > 0, "use modal.ts (confirmModal, promptModal, alertModal) instead of:\n  "
                + String.join("\n  ", found));
    }
}
