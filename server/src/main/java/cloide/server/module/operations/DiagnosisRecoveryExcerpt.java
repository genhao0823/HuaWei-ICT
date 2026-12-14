package cloide.server.module.operations;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 只取本项目、本告警、告警节点上已经成功的恢复核验。
 * 路径、键名、消息编号和订单编号留在中间件作业里，不进入草案。
 */
final class DiagnosisRecoveryExcerpt {
    static final int LIMIT = 1200;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ObjectMapper JSON = new ObjectMapper();

    private DiagnosisRecoveryExcerpt() {}

    static String load(JdbcTemplate jdbc, long project, OperationsService.Alert alert) {
        List<Row> rows = jdbc.query("""
                SELECT finished_at,kind,mode,evidence_json
                FROM project_middleware_operations
                WHERE project_id=? AND alert_id=? AND server_id=? AND action='restore' AND status='succeeded'
                  AND evidence_json IS NOT NULL
                ORDER BY finished_at DESC, id DESC
                LIMIT 6
                """, (rs, row) -> new Row(rs.getObject("finished_at", LocalDateTime.class), rs.getString("kind"),
                rs.getString("mode"), rs.getString("evidence_json")),
                project, alert.id(), alert.serverId());
        if (rows.isEmpty()) {
            return null;
        }
        Collections.reverse(rows);
        List<String> lines = new ArrayList<>();
        for (Row row : rows) {
            String line = line(row);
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

    private static String line(Row row) {
        if (row.finishedAt == null || row.kind == null || row.evidence == null) {
            return "";
        }
        JsonNode evidence;
        try {
            evidence = JSON.readTree(row.evidence);
        } catch (JsonProcessingException ex) {
            return "";
        }
        if (evidence == null || !evidence.isObject()) {
            return "";
        }
        String body = switch (row.kind) {
            case "postgres" -> postgres(row.mode, evidence);
            case "redis-persistent" -> redisPersistent(evidence);
            case "redis-cache" -> redisCache(evidence);
            case "rabbitmq" -> rabbit(evidence);
            default -> "";
        };
        if (body.isBlank()) {
            return "";
        }
        return TIME.format(row.finishedAt) + " " + body;
    }

    private static String postgres(String mode, JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "sourceWritable"))) {
            return "";
        }
        int restored = countLongs(evidence.path("restoredOrders"));
        if (restored < 1) {
            return "";
        }
        if ("pitr".equals(mode)) {
            int excluded = countLongs(evidence.path("excludedOrders"));
            if (excluded < 1 || text(evidence, "pointName") == null || text(evidence, "replayedLsn") == null) {
                return "";
            }
            return "postgres pitr restored " + restored + " excluded " + excluded + " sourceWritable";
        }
        if (!"logical".equals(mode)) {
            return "";
        }
        return "postgres logical restored " + restored + " sourceWritable";
    }

    private static String redisPersistent(JsonNode evidence) {
        JsonNode keys = evidence.path("keys");
        JsonNode ttls = evidence.path("ttlSeconds");
        if (!keys.isArray() || keys.isEmpty() || !ttls.isObject()) {
            return "";
        }
        for (JsonNode key : keys) {
            if (!key.isTextual() || key.textValue().isBlank() || !ttls.path(key.textValue()).canConvertToLong()) {
                return "";
            }
        }
        return "redis-persistent keys " + keys.size();
    }

    private static String redisCache(JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "emptyCache")) || !"application".equals(text(evidence, "sourceOfTruth"))) {
            return "";
        }
        return "redis-cache empty source application";
    }

    private static String rabbit(JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "topologyVerified"))) {
            return "";
        }
        JsonNode ids = evidence.path("messageIds");
        if (!ids.isArray() || ids.isEmpty()) {
            return "";
        }
        for (JsonNode id : ids) {
            if (!id.isTextual() || id.textValue().isBlank()) {
                return "";
            }
        }
        return "rabbitmq topology messages " + ids.size();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.booleanValue() : null;
    }

    /** 数组里出现非整数时返回 -1，整行不进入草案。 */
    private static int countLongs(JsonNode value) {
        if (!value.isArray()) {
            return -1;
        }
        int count = 0;
        for (JsonNode item : value) {
            if (!item.canConvertToLong()) {
                return -1;
            }
            count++;
        }
        return count;
    }

    private record Row(LocalDateTime finishedAt, String kind, String mode, String evidence) {}
}
