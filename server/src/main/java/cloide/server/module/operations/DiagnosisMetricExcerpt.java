package cloide.server.module.operations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只取告警节点在告警前 30 分钟内已经记下的主机采样。不读别的节点，也不读实时快照。 */
final class DiagnosisMetricExcerpt {
    static final int LIMIT = 1200;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private DiagnosisMetricExcerpt() {}

    static String load(JdbcTemplate jdbc, OperationsService.Alert alert) {
        if (alert.triggeredAt() == null) {
            return null;
        }
        LocalDateTime end = alert.triggeredAt().plusSeconds(1);
        List<Sample> samples = jdbc.query("""
                SELECT collected_at,cpu_percent,memory_percent,disk_percent,load_avg
                FROM metrics
                WHERE server_id=? AND collected_at>=? AND collected_at<?
                ORDER BY collected_at DESC, id DESC
                LIMIT 6
                """, (rs, row) -> new Sample(rs.getObject("collected_at", LocalDateTime.class),
                rs.getBigDecimal("cpu_percent"), rs.getBigDecimal("memory_percent"),
                rs.getBigDecimal("disk_percent"), rs.getBigDecimal("load_avg")),
                alert.serverId(), alert.triggeredAt().minusMinutes(30), end);
        if (samples.isEmpty()) {
            return null;
        }
        Collections.reverse(samples);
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

    private static String line(Sample sample) {
        if (sample.collectedAt == null) {
            return "";
        }
        StringBuilder text = new StringBuilder(TIME.format(sample.collectedAt));
        append(text, "cpu", sample.cpu);
        append(text, "memory", sample.memory);
        append(text, "disk", sample.disk);
        append(text, "load", sample.load);
        return text.length() == 19 ? "" : text.toString();
    }

    private static void append(StringBuilder text, String name, BigDecimal value) {
        if (value == null) {
            return;
        }
        text.append(' ').append(name).append(' ').append(value.stripTrailingZeros().toPlainString());
    }

    private record Sample(LocalDateTime collectedAt, BigDecimal cpu, BigDecimal memory, BigDecimal disk,
            BigDecimal load) {}
}
