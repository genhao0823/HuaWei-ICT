package cloide.server.module.system;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 平台管理员统一跨模块审计检索与合规导出。
 *
 * <p>九张既有审计表按分类逐表有界查询后在 Java 中做确定性归并，避免九路
 * UNION ALL 在 H2 与 MySQL 上的方言差异。只选择非敏感列，不返回任何明文凭据、
 * 密钥、Token、摘要、密文或大段正文。</p>
 */
@Service
public class AdminAuditService {

    public record AuditEvent(String eventId, String category, String action, Long actorId,
            String actorType, Long projectId, Long serverId, String targetType, String targetId,
            String summary, String occurredAt) {
    }

    public record AuditPage(List<AuditEvent> items, boolean hasMore, String nextCursor,
            List<String> categories) {
    }

    public record Export(byte[] content, String contentType, String filename, int count,
            boolean truncated) {
        public String text() {
            return new String(content, StandardCharsets.UTF_8);
        }
    }

    private record JsonExport(String exportedAt, int count, boolean truncated,
            List<String> categories, List<AuditEvent> items) {
    }

    private record EventRow(AuditEvent event, Instant occurredAt, String category, String eventId) {
    }

    private record Filters(List<Category> categories, Long actorId, Long projectId, Long serverId,
            LocalDateTime from, LocalDateTime to) {
    }

    private record Cursor(long epochMicros, Category category, String eventId, LocalDateTime time,
            Long numericTie) {
    }

    private record QueryResult(List<EventRow> rows, boolean hasMore) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern URLSAFE_BASE64 = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final String NDJSON_TYPE = "application/x-ndjson;charset=UTF-8";
    private static final String JSON_TYPE = "application/json;charset=UTF-8";
    private static final String CSV_TYPE = "text/csv;charset=UTF-8";
    private static final String CSV_HEADER =
            "event_id,category,action,actor_id,actor_type,project_id,server_id,target_type,target_id,"
                    + "summary,occurred_at";
    private static final Comparator<EventRow> ORDER = Comparator
            .comparing(EventRow::occurredAt, Comparator.reverseOrder())
            .thenComparing(EventRow::category, Comparator.reverseOrder())
            .thenComparing(EventRow::eventId, Comparator.reverseOrder());
    private static final Map<String, Category> CATEGORY_BY_KEY = java.util.Arrays.stream(Category.values())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Category::key, category -> category));
    private static final List<Category> ALL_CATEGORIES = java.util.Arrays.stream(Category.values())
            .sorted(Comparator.comparing(Category::key))
            .toList();

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;

    @Autowired
    public AdminAuditService(JdbcTemplate jdbc, ProjectAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    public AdminAuditService(JdbcTemplate jdbc, ProjectAccess access) {
        this(jdbc, access, Clock.systemUTC());
    }

    /** 统一检索：默认 50 条，范围 [1, 200]；游标用于确定性跨表分页。 */
    public AuditPage search(String category, Long actorId, Long projectId, Long serverId,
            String from, String to, Integer limit, String cursor) {
        access.requireAdmin();
        int effectiveLimit = parseLimit(limit, 50, 200);
        Filters filters = parseFilters(category, actorId, projectId, serverId, from, to);
        Cursor parsedCursor = parseCursor(cursor);
        QueryResult result = query(filters, effectiveLimit, parsedCursor);
        String nextCursor = result.hasMore() ? encodeCursor(result.rows().get(result.rows().size() - 1))
                : null;
        List<AuditEvent> items = result.rows().stream().map(EventRow::event).toList();
        List<String> categories = filters.categories().stream().map(Category::key).toList();
        return new AuditPage(items, result.hasMore(), nextCursor, categories);
    }

    /** 合规导出：默认 ndjson，limit 默认 500，范围 [1, 2000]。 */
    public Export export(String format, String category, Long actorId, Long projectId,
            Long serverId, String from, String to, Integer limit) {
        access.requireAdmin();
        String effectiveFormat = normalizeFormat(format);
        int effectiveLimit = parseLimit(limit, 500, 2000);
        Filters filters = parseFilters(category, actorId, projectId, serverId, from, to);
        QueryResult result = query(filters, effectiveLimit, null);
        List<AuditEvent> items = result.rows().stream().map(EventRow::event).toList();
        List<String> categories = filters.categories().stream().map(Category::key).toList();
        int count = items.size();
        boolean truncated = result.hasMore();
        return switch (effectiveFormat) {
            case "ndjson" -> new Export(ndjson(items), NDJSON_TYPE, "cloide-audit-events.ndjson",
                    count, truncated);
            case "json" -> new Export(json(items, categories, count, truncated), JSON_TYPE,
                    "cloide-audit-events.json", count, truncated);
            case "csv" -> new Export(csv(items), CSV_TYPE, "cloide-audit-events.csv",
                    count, truncated);
            default -> throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        };
    }

    private QueryResult query(Filters filters, int limit, Cursor cursor) {
        List<EventRow> merged = new ArrayList<>();
        for (Category category : filters.categories()) {
            List<String> conditions = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            if (filters.from() != null) {
                conditions.add(category.timeExpr + " >= ?");
                args.add(filters.from());
            }
            if (filters.to() != null) {
                conditions.add(category.timeExpr + " <= ?");
                args.add(filters.to());
            }
            if (filters.actorId() != null) {
                conditions.add(category.actorExpr + " = ?");
                args.add(filters.actorId());
            }
            if (filters.projectId() != null) {
                conditions.add(category.projectColumn + " = ?");
                args.add(filters.projectId());
            }
            if (filters.serverId() != null) {
                conditions.add(category.serverColumn + " = ?");
                args.add(filters.serverId());
            }
            if (cursor != null) {
                int comparison = category.key.compareTo(cursor.category().key);
                if (comparison > 0) {
                    conditions.add(category.timeExpr + " < ?");
                    args.add(cursor.time());
                } else if (comparison == 0) {
                    conditions.add("(" + category.timeExpr + " < ? OR (" + category.timeExpr
                            + " = ? AND " + category.tieExpr + " < ?))");
                    args.add(cursor.time());
                    args.add(cursor.time());
                    args.add(category.numericTie ? cursor.numericTie() : cursor.eventId());
                } else {
                    conditions.add(category.timeExpr + " <= ?");
                    args.add(cursor.time());
                }
            }
            StringBuilder sql = new StringBuilder("SELECT ").append(category.selectColumns)
                    .append(", ").append(category.timeExpr).append(" AS occurred_at FROM ")
                    .append(category.table);
            if (!conditions.isEmpty()) {
                sql.append(" WHERE ").append(String.join(" AND ", conditions));
            }
            sql.append(" ORDER BY ").append(category.timeExpr).append(" DESC, ")
                    .append(category.tieExpr).append(" DESC LIMIT ?");
            args.add(limit + 1);
            merged.addAll(jdbc.query(sql.toString(), (rs, rowNum) -> mapRow(category, rs),
                    args.toArray()));
        }
        merged.sort(ORDER);
        boolean hasMore = merged.size() > limit;
        List<EventRow> page = hasMore ? new ArrayList<>(merged.subList(0, limit)) : merged;
        return new QueryResult(page, hasMore);
    }

    private Filters parseFilters(String category, Long actorId, Long projectId, Long serverId,
            String from, String to) {
        Long effectiveActorId = requirePositive(actorId);
        Long effectiveProjectId = requirePositive(projectId);
        Long effectiveServerId = requirePositive(serverId);
        Instant fromInstant = parseTimestamp(from);
        Instant toInstant = parseTimestamp(to);
        if (fromInstant != null && toInstant != null && fromInstant.isAfter(toInstant)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        List<Category> participating = parseCategories(category).stream()
                .filter(item -> effectiveProjectId == null || item.projectColumn != null)
                .filter(item -> effectiveServerId == null || item.serverColumn != null)
                .sorted(Comparator.comparing(Category::key))
                .toList();
        LocalDateTime fromTime = toUtcMicros(fromInstant);
        LocalDateTime toTime = toUtcMicros(toInstant);
        return new Filters(participating, effectiveActorId, effectiveProjectId, effectiveServerId,
                fromTime, toTime);
    }

    private static List<Category> parseCategories(String raw) {
        if (raw == null || raw.isBlank()) {
            return ALL_CATEGORIES;
        }
        TreeSet<Category> selected = new TreeSet<>(Comparator.comparing(Category::key));
        for (String token : raw.split(",", -1)) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Category category = CATEGORY_BY_KEY.get(trimmed);
            if (category == null) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            selected.add(category);
        }
        return selected.isEmpty() ? ALL_CATEGORIES : List.copyOf(selected);
    }

    private static Long requirePositive(Long value) {
        if (value != null && value <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value;
    }

    private static int parseLimit(Integer limit, int defaultValue, int max) {
        int value = limit == null ? defaultValue : limit;
        if (value < 1 || value > max) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value;
    }

    private static Instant parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException first) {
            try {
                return Instant.parse(text);
            } catch (DateTimeParseException second) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
        }
    }

    private static LocalDateTime toUtcMicros(Instant instant) {
        if (instant == null) {
            return null;
        }
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static Cursor parseCursor(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty() || text.indexOf('=') >= 0 || !URLSAFE_BASE64.matcher(text).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String[] parts = payload.split("\\|", -1);
        if (parts.length != 3) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long epochMicros;
        try {
            epochMicros = Long.parseLong(parts[0]);
        } catch (NumberFormatException invalid) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Category category = CATEGORY_BY_KEY.get(parts[1]);
        if (category == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String eventId = parts[2];
        if (eventId.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Long numericTie = null;
        if (category.numericTie) {
            String prefix = category == Category.PROJECT_MEMBER ? "pm-" : "mg-";
            if (!eventId.startsWith(prefix) || eventId.length() != prefix.length() + 20) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            String digits = eventId.substring(prefix.length());
            if (!digits.chars().allMatch(Character::isDigit)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            try {
                numericTie = Long.parseLong(digits);
            } catch (NumberFormatException invalid) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
        } else if (!UUID_PATTERN.matcher(eventId).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        LocalDateTime time = LocalDateTime.ofEpochSecond(
                Math.floorDiv(epochMicros, 1_000_000L),
                (int) (Math.floorMod(epochMicros, 1_000_000L) * 1_000L), ZoneOffset.UTC);
        return new Cursor(epochMicros, category, eventId, time, numericTie);
    }

    private static String encodeCursor(EventRow row) {
        Instant occurredAt = row.occurredAt();
        long micros = occurredAt.getEpochSecond() * 1_000_000L + occurredAt.getNano() / 1_000L;
        String payload = micros + "|" + row.category() + "|" + row.eventId();
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static String normalizeFormat(String format) {
        String value = format == null || format.isBlank() ? "ndjson"
                : format.trim().toLowerCase(Locale.ROOT);
        if (!"ndjson".equals(value) && !"json".equals(value) && !"csv".equals(value)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value;
    }

    private static EventRow mapRow(Category category, ResultSet rs) throws SQLException {
        LocalDateTime occurred = rs.getObject("occurred_at", LocalDateTime.class);
        Instant instant = occurred.toInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        String occurredAt = instant.toString();
        return switch (category) {
            case PROJECT_MEMBER -> {
                long id = rs.getLong("id");
                String eventId = String.format(Locale.ROOT, "pm-%020d", id);
                Long actorId = nullableLong(rs, "actor_id");
                String summary = "from=" + textOrNone(rs.getString("from_role"))
                        + " to=" + textOrNone(rs.getString("to_role"));
                String detail = rs.getString("detail");
                if (detail != null && !detail.isBlank()) {
                    String safeDetail = detail.replace('\r', ' ').replace('\n', ' ').trim();
                    if (!safeDetail.isEmpty()) {
                        if (safeDetail.length() > 255) {
                            safeDetail = safeDetail.substring(0, 255);
                        }
                        summary += " detail=" + safeDetail;
                    }
                }
                AuditEvent event = new AuditEvent(eventId, "project_member",
                        rs.getString("action"), actorId, rs.getString("actor_type"),
                        rs.getLong("project_id"), null, "project_member",
                        String.valueOf(rs.getLong("user_id")), summary, occurredAt);
                yield new EventRow(event, instant, "project_member", eventId);
            }
            case AGENT_TOKEN -> {
                String eventId = rs.getString("event_id");
                Long actorId = nullableLong(rs, "actor_id");
                String actorType = actorId != null && actorId == 0L ? "system" : "user";
                long serverId = rs.getLong("server_id");
                String action = rs.getString("action");
                String summary = "action=" + action + " server=" + serverId;
                AuditEvent event = new AuditEvent(eventId, "agent_token", action, actorId,
                        actorType, null, serverId, "server", String.valueOf(serverId), summary,
                        occurredAt);
                yield new EventRow(event, instant, "agent_token", eventId);
            }
            case MODEL_GATEWAY_KEY -> {
                long id = rs.getLong("id");
                String eventId = String.format(Locale.ROOT, "mg-%020d", id);
                long projectId = rs.getLong("project_id");
                String summary = "version=" + rs.getLong("previous_version") + "->"
                        + rs.getLong("version") + " masked=" + rs.getString("api_key_masked");
                AuditEvent event = new AuditEvent(eventId, "model_gateway_key", "rotate",
                        nullableLong(rs, "rotated_by"), "user", projectId, null, "model_gateway",
                        String.valueOf(projectId), summary, occurredAt);
                yield new EventRow(event, instant, "model_gateway_key", eventId);
            }
            case GITHUB_APP_CREDENTIAL -> {
                String eventId = rs.getString("check_id");
                String fingerprint = rs.getString("private_key_fingerprint");
                if (fingerprint == null || fingerprint.isBlank()) {
                    fingerprint = "none";
                }
                String summary = "configured=" + readBoolean(rs, "app_configured")
                        + " keyReadable=" + readBoolean(rs, "private_key_readable")
                        + " webhookReady=" + readBoolean(rs, "webhook_secret_ready")
                        + " sources=" + nullToEmpty(rs.getString("webhook_secret_sources"))
                        + " fingerprint=" + fingerprint;
                AuditEvent event = new AuditEvent(eventId, "github_app_credential", "check",
                        nullableLong(rs, "actor_id"), "user", null, null, "github_app", "github_app",
                        summary, occurredAt);
                yield new EventRow(event, instant, "github_app_credential", eventId);
            }
            case DATABASE_CREDENTIAL -> {
                String eventId = rs.getString("rotation_id");
                String summary = "changed=" + readBoolean(rs, "changed");
                AuditEvent event = new AuditEvent(eventId, "database_credential", "reload",
                        nullableLong(rs, "actor_id"), "user", null, null, "database_pool",
                        "platform_db", summary, occurredAt);
                yield new EventRow(event, instant, "database_credential", eventId);
            }
            case CREDENTIAL_KEY -> {
                String eventId = rs.getString("reencryption_id");
                String keyId = rs.getString("target_key_id");
                String summary = "activeKeyId=" + keyId
                        + " servers=" + rs.getLong("servers_reencrypted")
                        + " ai=" + rs.getLong("ai_configs_reencrypted")
                        + " gateways=" + rs.getLong("model_gateways_reencrypted")
                        + " bootstrap=" + rs.getLong("bootstrap_reencrypted")
                        + " alreadyCurrent=" + rs.getLong("already_current");
                AuditEvent event = new AuditEvent(eventId, "credential_key", "reencrypt",
                        nullableLong(rs, "actor_id"), "user", null, null, "credential_key_ring",
                        keyId, summary, occurredAt);
                yield new EventRow(event, instant, "credential_key", eventId);
            }
            case CLUSTER_EVICTION -> {
                String eventId = rs.getString("event_id");
                String instanceId = rs.getString("instance_id");
                String summary = "removedOwners=" + rs.getLong("removed_owners")
                        + " removedLeases=" + rs.getLong("removed_leases")
                        + " removedWorkspaceRoutes=" + rs.getLong("removed_workspace_routes");
                AuditEvent event = new AuditEvent(eventId, "cluster_eviction", "evict",
                        nullableLong(rs, "actor_id"), "user", null, null, "cluster_instance",
                        instanceId, summary, occurredAt);
                yield new EventRow(event, instant, "cluster_eviction", eventId);
            }
            case RELEASE_AUTHORIZATION -> {
                String eventId = rs.getString("id");
                long projectId = rs.getLong("project_id");
                long serverId = rs.getLong("server_id");
                String summary = "env=" + rs.getString("environment")
                        + " service=" + rs.getString("service")
                        + " delivery=" + rs.getString("delivery")
                        + " migration=" + rs.getString("migration_phase");
                AuditEvent event = new AuditEvent(eventId, "release_authorization", "authorize",
                        nullableLong(rs, "approved_by"), "user", projectId, serverId, "release",
                        rs.getString("artifact_id"), summary, occurredAt);
                yield new EventRow(event, instant, "release_authorization", eventId);
            }
            case ACCEPTANCE -> {
                String eventId = rs.getString("id");
                Long signedBy = nullableLong(rs, "signed_by");
                Long actorId = signedBy != null ? signedBy : nullableLong(rs, "created_by");
                String evidence = rs.getString("evidence_sha256");
                if (evidence == null || evidence.isBlank()) {
                    evidence = "none";
                }
                String summary = "status=" + rs.getString("status")
                        + " evidenceSha256=" + evidence;
                AuditEvent event = new AuditEvent(eventId, "acceptance", rs.getString("status"),
                        actorId, "user", rs.getLong("project_id"), null, "acceptance_record",
                        rs.getString("merge_run_id"), summary, occurredAt);
                yield new EventRow(event, instant, "acceptance", eventId);
            }
        };
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        Object raw = rs.getObject(column);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(raw.toString());
    }

    private static boolean readBoolean(ResultSet rs, String column) throws SQLException {
        Object raw = rs.getObject(column);
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof Number number) {
            return number.intValue() != 0;
        }
        String text = raw.toString();
        return "1".equals(text) || "true".equalsIgnoreCase(text);
    }

    private static String textOrNone(String value) {
        return value == null || value.isBlank() ? "none" : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private byte[] ndjson(List<AuditEvent> items) {
        StringBuilder builder = new StringBuilder();
        for (AuditEvent event : items) {
            builder.append(toJson(event)).append('\n');
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] json(List<AuditEvent> items, List<String> categories, int count,
            boolean truncated) {
        JsonExport payload = new JsonExport(
                Instant.now(clock).truncatedTo(ChronoUnit.MICROS).toString(),
                count, truncated, categories, items);
        return toJson(payload).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] csv(List<AuditEvent> items) {
        StringBuilder builder = new StringBuilder();
        builder.append(CSV_HEADER).append('\n');
        for (AuditEvent event : items) {
            builder.append(csvCell(event.eventId())).append(',')
                    .append(csvCell(event.category())).append(',')
                    .append(csvCell(event.action())).append(',')
                    .append(csvCell(event.actorId())).append(',')
                    .append(csvCell(event.actorType())).append(',')
                    .append(csvCell(event.projectId())).append(',')
                    .append(csvCell(event.serverId())).append(',')
                    .append(csvCell(event.targetType())).append(',')
                    .append(csvCell(event.targetId())).append(',')
                    .append(csvCell(event.summary())).append(',')
                    .append(csvCell(event.occurredAt())).append('\n');
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csvCell(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        boolean dangerous = !text.isEmpty()
                && "=+-@\t\r".indexOf(text.charAt(0)) >= 0;
        String sanitized = text.replace('\r', ' ').replace('\n', ' ');
        if (dangerous) {
            sanitized = "'" + sanitized;
        }
        if (sanitized.indexOf(',') >= 0 || sanitized.indexOf('"') >= 0) {
            sanitized = "\"" + sanitized.replace("\"", "\"\"") + "\"";
        }
        return sanitized;
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
    }

    private enum Category {
        ACCEPTANCE("acceptance", "project_acceptance_records",
                "COALESCE(signed_at, created_at)", "id", "COALESCE(signed_by, created_by)",
                "project_id", null,
                "id, project_id, status, signed_by, created_by, merge_run_id, evidence_sha256",
                false),
        AGENT_TOKEN("agent_token", "agent_token_audit_events", "created_at", "event_id",
                "actor_id", null, "server_id",
                "event_id, server_id, action, actor_id", false),
        CLUSTER_EVICTION("cluster_eviction", "cluster_instance_evictions", "created_at",
                "event_id", "actor_id", null, null,
                "event_id, instance_id, actor_id, removed_owners, removed_leases, "
                        + "removed_workspace_routes", false),
        CREDENTIAL_KEY("credential_key", "credential_key_reencryptions", "executed_at",
                "reencryption_id", "actor_id", null, null,
                "reencryption_id, actor_id, target_key_id, servers_reencrypted, "
                        + "ai_configs_reencrypted, model_gateways_reencrypted, "
                        + "bootstrap_reencrypted, already_current", false),
        DATABASE_CREDENTIAL("database_credential", "database_credential_rotations",
                "rotated_at", "rotation_id", "actor_id", null, null,
                "rotation_id, actor_id, changed", false),
        GITHUB_APP_CREDENTIAL("github_app_credential", "github_app_credential_checks",
                "checked_at", "check_id", "actor_id", null, null,
                "check_id, actor_id, app_configured, private_key_readable, "
                        + "private_key_fingerprint, webhook_secret_ready, webhook_secret_sources",
                false),
        MODEL_GATEWAY_KEY("model_gateway_key", "project_model_gateway_key_rotations",
                "rotated_at", "id", "rotated_by", "project_id", null,
                "id, project_id, rotated_by, previous_version, version, api_key_masked",
                true),
        PROJECT_MEMBER("project_member", "project_member_audit", "created_at", "id",
                "actor_id", "project_id", null,
                "id, project_id, user_id, actor_id, actor_type, action, from_role, to_role, "
                        + "detail", true),
        RELEASE_AUTHORIZATION("release_authorization", "release_authorizations", "created_at",
                "id", "approved_by", "project_id", "server_id",
                "id, project_id, environment, service, server_id, artifact_id, "
                        + "migration_phase, delivery, approved_by", false);

        private final String key;
        private final String table;
        private final String timeExpr;
        private final String tieExpr;
        private final String actorExpr;
        private final String projectColumn;
        private final String serverColumn;
        private final String selectColumns;
        private final boolean numericTie;

        Category(String key, String table, String timeExpr, String tieExpr, String actorExpr,
                String projectColumn, String serverColumn, String selectColumns,
                boolean numericTie) {
            this.key = key;
            this.table = table;
            this.timeExpr = timeExpr;
            this.tieExpr = tieExpr;
            this.actorExpr = actorExpr;
            this.projectColumn = projectColumn;
            this.serverColumn = serverColumn;
            this.selectColumns = selectColumns;
            this.numericTie = numericTie;
        }

        String key() {
            return key;
        }
    }
}
