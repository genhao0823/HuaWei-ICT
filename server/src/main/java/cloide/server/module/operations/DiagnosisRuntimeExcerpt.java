package cloide.server.module.operations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只取本项目、告警节点和同一环境在告警前 30 分钟内上报的应用错误率、消息积压与已脱敏节点日志。 */
final class DiagnosisRuntimeExcerpt {
    static final int LIMIT = 1200;
    private static final int PER_KIND = 3;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private DiagnosisRuntimeExcerpt() {}

    static String load(JdbcTemplate jdbc, long project, OperationsService.Alert alert) {
        if (alert.triggeredAt() == null || alert.environment() == null || alert.environment().isBlank()) {
            return null;
        }
        LocalDateTime start = alert.triggeredAt().minusMinutes(30);
        LocalDateTime end = alert.triggeredAt().plusSeconds(1);
        List<Sample> samples = new ArrayList<>();
        samples.addAll(loadKind(jdbc, project, alert, "error_rate", start, end));
        samples.addAll(loadKind(jdbc, project, alert, "backlog", start, end));
        samples.addAll(loadKind(jdbc, project, alert, "node_log", start, end));
        if (samples.isEmpty()) {
            return null;
        }
        samples.sort(Comparator.comparing(Sample::observedAt).thenComparingLong(Sample::id));
        List<String> lines = new ArrayList<>();
        for (Sample sample : samples) {
            String line = line(sample);
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        String joined = String.join("\n", lines);
        if (joined.length() > LIMIT) {
            joined = joined.substring(joined.length() - LIMIT);
        }
        return joined;
    }

    private static List<Sample> loadKind(JdbcTemplate jdbc, long project, OperationsService.Alert alert,
            String kind, LocalDateTime start, LocalDateTime end) {
        return jdbc.query("""
                SELECT id,observed_at,service,numeric_value,log_excerpt
                FROM project_runtime_observations
                WHERE project_id=? AND server_id=? AND environment=? AND kind=?
                  AND observed_at>=? AND observed_at<?
                ORDER BY observed_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new Sample(rs.getLong("id"),
                rs.getObject("observed_at", LocalDateTime.class), rs.getString("service"), kind,
                rs.getBigDecimal("numeric_value"), rs.getString("log_excerpt")),
                project, alert.serverId(), alert.environment(), kind, start, end, PER_KIND);
    }

    private static String line(Sample sample) {
        if (sample.observedAt() == null || sample.service() == null || sample.service().isBlank()) {
            return "";
        }
        String body = switch (sample.kind()) {
            case "error_rate" -> sample.value() == null ? "" : number(sample.value()) + "%";
            case "backlog" -> sample.value() == null ? "" : number(sample.value());
            case "node_log" -> sample.log() == null ? "" : sample.log();
            default -> "";
        };
        if (body.isBlank()) {
            return "";
        }
        return TIME.format(sample.observedAt()) + " " + sample.kind() + " " + sample.service() + " " + body;
    }

    private static String number(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private record Sample(long id, LocalDateTime observedAt, String service, String kind, BigDecimal value,
            String log) {}
}
