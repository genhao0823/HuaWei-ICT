package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 比较响应只保留路径。补丁正文可以出现在原始 JSON 里，但不能进入返回值。 */
class GitHubComparePathsTests {
    private final GitHubApp app = new GitHubApp(new ObjectMapper(), Clock.systemUTC(),
            URI.create("https://api.github.com"), "", "", 0, "acme", "acme/template", "", Duration.ofSeconds(5));

    @Test
    void parseDropsPatchAndStopsAtThirtyTwo() {
        var one = app.parseCompare("""
                {"files":[{"filename":"Order.java","status":"modified","patch":"secret-patch-body"}]}
                """.getBytes(StandardCharsets.UTF_8));
        assertEquals("Order.java", one.paths().getFirst().path());
        assertEquals("modified", one.paths().getFirst().status());
        assertNull(one.paths().getFirst().previousPath());
        assertFalse(one.truncated());
        assertFalse(one.toString().contains("secret-patch-body"));

        var files = new StringBuilder("{\"files\":[");
        for (int i = 0; i < 33; i++) {
            if (i > 0) files.append(',');
            files.append("{\"filename\":\"f").append(i).append(".java\",\"status\":\"added\",\"patch\":\"secret-patch-body\"}");
        }
        files.append("]}");
        var page = app.parseCompare(files.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(32, page.paths().size());
        assertTrue(page.truncated());
        assertFalse(page.oversized());
        assertEquals("f0.java", page.paths().getFirst().path());
        assertEquals("f31.java", page.paths().get(31).path());
        assertFalse(page.toString().contains("secret-patch-body"));
    }

    @Test
    void oversizedBodyIsNotParsed() {
        var huge = app.bounded(new byte[2 * 1024 * 1024 + 1]);
        assertTrue(huge.paths().isEmpty());
        assertTrue(huge.truncated());
        assertTrue(huge.oversized());
    }
}
