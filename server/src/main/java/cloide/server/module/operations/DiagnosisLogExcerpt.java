package cloide.server.module.operations;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只取本项目、告警节点和同一环境在告警前 30 分钟内已经记下的作业日志，并在交给模型和审查者之前脱敏。 */
final class DiagnosisLogExcerpt {
    static final int LIMIT = 1200;
    private static final int SEGMENT_LIMIT = 400;
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(password|passwd|token|api[_-]?key|secret)\\s*[=:]\\s*\\S+");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+\\S+");
    private static final Pattern USERINFO = Pattern.compile("://[^/\\s:]+:[^/\\s@]+@");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern SHA_TEXT = Pattern.compile("\\b[0-9a-fA-F]{40}\\b");

    private DiagnosisLogExcerpt() {}

    static String load(JdbcTemplate jdbc, long project, OperationsService.Alert alert) {
        if (alert.triggeredAt() == null || alert.environment() == null || alert.environment().isBlank()) {
            return null;
        }
        LocalDateTime end = alert.triggeredAt().plusSeconds(1);
        List<String> lines = jdbc.query("""
                SELECT l.log_text
                FROM project_runs r
                JOIN project_run_logs l ON l.job_id = r.job_id
                WHERE r.project_id=? AND r.server_id=? AND r.environment=?
                  AND r.created_at>=? AND r.created_at<?
                ORDER BY r.id DESC, l.seq DESC
                LIMIT 8
                """, (rs, row) -> rs.getString(1), project, alert.serverId(), alert.environment(),
                alert.triggeredAt().minusMinutes(30), end);
        if (lines.isEmpty()) {
            return null;
        }
        Collections.reverse(lines);
        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            String redacted = redact(line == null ? "" : line);
            if (!redacted.isBlank()) {
                kept.add(redacted);
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        String joined = String.join("\n", kept);
        if (joined.length() > LIMIT) {
            joined = joined.substring(joined.length() - LIMIT);
        }
        return joined;
    }

    /** 先去掉凭据和可能被当成发布编号的标识，再截断。截断发生在脱敏之后，避免半截口令留在尾部。 */
    static String redact(String text) {
        String value = text.replaceAll("\\p{Cntrl}+", " ");
        value = BEARER.matcher(value).replaceAll("Bearer [secret]");
        value = SECRET.matcher(value).replaceAll("$1=[secret]");
        value = USERINFO.matcher(value).replaceAll("://[secret]@");
        value = UUID_TEXT.matcher(value).replaceAll("[id]");
        value = SHA_TEXT.matcher(value).replaceAll("[commit]");
        value = value.strip().replaceAll(" {2,}", " ");
        if (value.length() > SEGMENT_LIMIT) {
            value = value.substring(value.length() - SEGMENT_LIMIT);
        }
        return value;
    }
}
