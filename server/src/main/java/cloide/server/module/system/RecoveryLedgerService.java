package cloide.server.module.system;

import cloide.server.module.project.service.ProjectAccess;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 恢复模式放开派发前，给平台管理员看这份库里尚未收敛的作业、连接检查、应用账号认证检查、已撤销的节点令牌、
 * 记录在库里的当前健康版本、仍会恢复的工作区访问，以及库内的模式版本、行数、
 * 节点分配和认领状态。只读当前数据库。停机时间、备份字节数、Redis 会话、
 * 源库在快照之后的变更、节点此刻是否在线，都不在这里。
 */
@Service
public class RecoveryLedgerService {
    /** 每类最多返回的行数。总数仍完整，超出时 truncated 为 true。 */
    static final int PAGE = 32;
    /** 秒始终写出。OffsetDateTime 默认格式会在整秒时省掉 :00。 */
    private static final DateTimeFormatter INSTALLED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    /**
     * 同一节点、同一服务的站点链接和消费者链接各留代次最高的健康发布。
     * 后健康的消费者不能把仍留在站点上的版本从这份名单里拿掉。
     */
    private static final String CURRENT_HEALTHY = """
             FROM project_releases r
             JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
             WHERE r.status='healthy'
             AND NOT EXISTS (
               SELECT 1 FROM project_releases newer
               WHERE newer.project_id=r.project_id AND newer.environment=r.environment
                 AND newer.service=r.service AND newer.server_id=r.server_id
                 AND newer.delivery=r.delivery
                 AND newer.status='healthy' AND newer.generation>r.generation)
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final boolean recoveryMode;
    private final Clock clock;

    public RecoveryLedgerService(JdbcTemplate jdbc, ProjectAccess access,
            @Value("${cloide.engineering.recovery:false}") boolean recoveryMode, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.recoveryMode = recoveryMode;
        this.clock = clock;
    }

    public record Item(String id, long projectId, long serverId, String status, String detail) {}

    public record Bucket(long total, boolean truncated, List<Item> items) {}

    public record TokenRevocations(long total, boolean truncated, List<Long> serverIds) {}

    public record Deployment(String releaseId, long projectId, long serverId, String environment, String service,
            long generation, String sha256, String delivery) {}

    public record Deployments(long total, boolean truncated, List<Deployment> items) {}

    public record WorkspaceHold(String id, long projectId, long serverId, String desiredState, long openCredentials) {}

    public record WorkspaceHolds(long total, boolean truncated, List<WorkspaceHold> items) {}

    /** 行数是表里的行，不是备份文件的字节。 */
    public record Volume(long servers, long assignments, long releases, long artifacts, long activeWorkspaces) {}

    public record Assignment(long projectId, long serverId, String environment) {}

    public record Assignments(long total, boolean truncated, List<Assignment> items) {}

    /** claim 只取 revoked、claimed、unclaimed。不返回令牌摘要。 */
    public record NodeClaim(long serverId, String claim) {}

    public record NodeClaims(long total, boolean truncated, List<NodeClaim> items) {}

    /** 仍处于排空状态的节点；停止排空后表中不再有该行。 */
    public record Drain(long serverId, long requestedBy, String requestedAt) {}

    public record NodeDrains(long total, boolean truncated, List<Drain> items) {}

    /** 库中记录的节点连接归属；不是节点当前在线状态。 */
    public record ConnectionOwner(long serverId, String instanceId, String claimedAt) {}

    public record ConnectionOwners(long total, boolean truncated, List<ConnectionOwner> items) {}

    /** 库中记录的节点派发租约；expired 按账本读取时刻计算。 */
    public record DispatchLease(long serverId, String holder, String leasedUntil, boolean expired) {}

    public record DispatchLeases(long total, boolean truncated, List<DispatchLease> items) {}

    /** 库内登记的工作区路由归属；不含 hostname、票据或凭据。 */
    public record WorkspaceRoute(String workspaceId, long projectId, long serverId, String instanceId,
            long revocationEpoch, String heartbeatAt) {}

    public record WorkspaceRoutes(long total, boolean truncated, List<WorkspaceRoute> items) {}

    /**
     * schemaInstalledAt 是 Flyway 成功记录的 installed_on，按库内 UTC 墙钟写成带 Z 的时间。
     * 它不是备份时刻，也不是停机时长。
     */
    public record Footprint(String schemaVersion, String schemaInstalledAt, Volume volume,
            Assignments assignments, NodeClaims nodeClaims) {}

    public record Ledger(boolean recoveryMode, String coverage, TokenRevocations revokedAgentTokens,
            Bucket runs, Bucket releases, Bucket syncs, Bucket middlewareOperations, Bucket mergeRuns,
            Bucket codingTasks, Bucket connectionChecks, Bucket authChecks, NodeDrains nodeDrains,
            ConnectionOwners connectionOwners, DispatchLeases dispatchLeases,
            Deployments deployments, WorkspaceHolds workspaceHolds, WorkspaceRoutes workspaceRoutes,
            Footprint footprint) {}

    public Ledger read() {
        access.requireAdmin();
        return new Ledger(recoveryMode, "database_only", revokedTokens(),
                open("project_runs", "job_id", "commit_sha",
                        "status IN ('dispatched','running','cancelling','uncertain')"),
                open("project_releases", "id",
                        "CONCAT(environment,' ',service,' ',CASE WHEN delivery='consumer' THEN 'consumer' ELSE 'http' END)",
                        "status IN ('queued','applying','uncertain')"),
                open("source_syncs", "sync_id", "commit_sha",
                        "status IN ('queued','preparing','transferring','verifying','cancelling','uncertain')"),
                open("project_middleware_operations", "operation_id", "action",
                        "status IN ('queued','accepted','uncertain')"),
                open("project_merge_runs", "id", "last_error",
                        "status IN ('awaiting_confirmation','syncing','queued','dispatched','paused')"),
                open("project_coding_tasks", "task_id", "repository",
                        "status IN ('queued','running','awaiting_approval','cancelling','uncertain')"),
                connectionChecks(), authChecks(), nodeDrains(), connectionOwners(), dispatchLeases(),
                deployments(), workspaceHolds(), workspaceRoutes(), footprint());
    }

    private Bucket connectionChecks() {
        String from = " FROM project_connection_checks WHERE status IN ('queued','accepted','uncertain')";
        long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class);
        List<Item> rows = jdbc.query("""
                SELECT check_id AS item_id, project_id, app_server_id AS server_id, status,
                       CONCAT('dependency ', dependency_id) AS detail
                """ + from + " ORDER BY created_at, check_id LIMIT " + (PAGE + 1),
                (rs, row) -> new Item(rs.getString("item_id"), rs.getLong("project_id"),
                        rs.getLong("server_id"), rs.getString("status"), rs.getString("detail")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new Bucket(total, truncated, rows);
    }

    private Bucket authChecks() {
        String from = " FROM project_connection_auth_checks WHERE status IN ('queued','accepted','uncertain')";
        long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class);
        List<Item> rows = jdbc.query("""
                SELECT check_id AS item_id, project_id, middleware_server_id AS server_id, status,
                       CONCAT('dependency ', dependency_id) AS detail
                """ + from + " ORDER BY created_at, check_id LIMIT " + (PAGE + 1),
                (rs, row) -> new Item(rs.getString("item_id"), rs.getLong("project_id"),
                        rs.getLong("server_id"), rs.getString("status"), rs.getString("detail")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new Bucket(total, truncated, rows);
    }

    private NodeDrains nodeDrains() {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM server_drains", Long.class);
        List<Drain> rows = jdbc.query("""
                SELECT server_id,requested_by,requested_at
                FROM server_drains ORDER BY requested_at, server_id LIMIT
                """ + (PAGE + 1), (rs, row) -> new Drain(rs.getLong("server_id"), rs.getLong("requested_by"),
                installedAt(rs.getObject("requested_at", LocalDateTime.class))));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new NodeDrains(total, truncated, rows);
    }

    private ConnectionOwners connectionOwners() {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM node_connection_owners", Long.class);
        List<ConnectionOwner> rows = jdbc.query("""
                SELECT server_id, instance_id, claimed_at
                FROM node_connection_owners ORDER BY server_id LIMIT
                """ + (PAGE + 1), (rs, row) -> new ConnectionOwner(rs.getLong("server_id"),
                rs.getString("instance_id"), installedAt(rs.getObject("claimed_at", LocalDateTime.class))));
        boolean truncated = rows.size() > PAGE;
        if (truncated) rows = List.copyOf(rows.subList(0, PAGE));
        return new ConnectionOwners(total, truncated, rows);
    }

    private DispatchLeases dispatchLeases() {
        long now = clock.instant().getEpochSecond();
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM node_dispatch_leases", Long.class);
        List<DispatchLease> rows = jdbc.query("""
                SELECT server_id, holder, leased_until
                FROM node_dispatch_leases ORDER BY server_id LIMIT
                """ + (PAGE + 1), (rs, row) -> {
            LocalDateTime until = rs.getObject("leased_until", LocalDateTime.class);
            return new DispatchLease(rs.getLong("server_id"), rs.getString("holder"),
                    installedAt(until), until != null && until.toEpochSecond(ZoneOffset.UTC) <= now);
        });
        boolean truncated = rows.size() > PAGE;
        if (truncated) rows = List.copyOf(rows.subList(0, PAGE));
        return new DispatchLeases(total, truncated, rows);
    }

    private Deployments deployments() {
        long total = jdbc.queryForObject("SELECT COUNT(*)" + CURRENT_HEALTHY, Long.class);
        List<Deployment> rows = jdbc.query("""
                SELECT r.id, r.project_id, r.server_id, r.environment, r.service, r.generation, a.sha256, r.delivery
                """ + CURRENT_HEALTHY + " ORDER BY r.created_at, r.id LIMIT " + (PAGE + 1),
                (rs, row) -> new Deployment(rs.getString("id"), rs.getLong("project_id"), rs.getLong("server_id"),
                        rs.getString("environment"), rs.getString("service"), rs.getLong("generation"),
                        rs.getString("sha256"), rs.getString("delivery")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new Deployments(total, truncated, rows);
    }

    private WorkspaceHolds workspaceHolds() {
        long now = clock.instant().getEpochSecond();
        String where = """
                 FROM workspaces w
                 WHERE w.active=TRUE AND (w.desired_state='running' OR EXISTS (
                   SELECT 1 FROM workspace_credentials c
                   WHERE c.workspace_id=w.id AND c.expires_at>?))
                """;
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, now);
        List<WorkspaceHold> rows = jdbc.query("""
                SELECT w.id, w.project_id, w.server_id, w.desired_state,
                       (SELECT COUNT(*) FROM workspace_credentials c
                        WHERE c.workspace_id=w.id AND c.expires_at>?) AS open_credentials
                """ + where + " ORDER BY w.created_at, w.id LIMIT " + (PAGE + 1),
                (rs, row) -> new WorkspaceHold(rs.getString("id"), rs.getLong("project_id"), rs.getLong("server_id"),
                        rs.getString("desired_state"), rs.getLong("open_credentials")), now, now);
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new WorkspaceHolds(total, truncated, rows);
    }

    private WorkspaceRoutes workspaceRoutes() {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM workspace_routes", Long.class);
        List<WorkspaceRoute> rows = jdbc.query("""
                SELECT workspace_id, project_id, server_id, instance_id, revocation_epoch, heartbeat_at
                FROM workspace_routes ORDER BY workspace_id LIMIT
                """ + (PAGE + 1), (rs, row) -> new WorkspaceRoute(rs.getString("workspace_id"),
                rs.getLong("project_id"), rs.getLong("server_id"), rs.getString("instance_id"),
                rs.getLong("revocation_epoch"), installedAt(rs.getObject("heartbeat_at", LocalDateTime.class))));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new WorkspaceRoutes(total, truncated, rows);
    }

    private Bucket open(String table, String idColumn, String detailExpression, String where) {
        String from = " FROM " + table + " WHERE " + where;
        long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class);
        List<Item> rows = jdbc.query("SELECT " + idColumn + " AS item_id, project_id, server_id, status, "
                + detailExpression + " AS detail" + from + " ORDER BY created_at, " + idColumn + " LIMIT "
                + (PAGE + 1), (rs, row) -> new Item(rs.getString("item_id"), rs.getLong("project_id"),
                rs.getLong("server_id"), rs.getString("status"), rs.getString("detail")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new Bucket(total, truncated, rows);
    }

    private TokenRevocations revokedTokens() {
        String where = " FROM servers WHERE deleted=0 AND agent_token_revoked_at IS NOT NULL";
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class);
        List<Long> ids = jdbc.query("SELECT id" + where + " ORDER BY id LIMIT " + (PAGE + 1),
                (rs, row) -> rs.getLong("id"));
        boolean truncated = ids.size() > PAGE;
        if (truncated) {
            ids = List.copyOf(ids.subList(0, PAGE));
        }
        return new TokenRevocations(total, truncated, ids);
    }

    private Footprint footprint() {
        List<SchemaMark> marks = jdbc.query("""
                SELECT version, installed_on FROM flyway_schema_history
                WHERE success=1 ORDER BY installed_rank DESC LIMIT 1
                """, (rs, row) -> new SchemaMark(rs.getString("version"), installedAt(rs.getObject(
                "installed_on", LocalDateTime.class))));
        SchemaMark mark = marks.isEmpty() ? new SchemaMark(null, null) : marks.getFirst();
        return new Footprint(mark.version(), mark.installedAt(), volume(), assignments(), nodeClaims());
    }

    private static String installedAt(LocalDateTime installed) {
        return installed == null ? null : INSTALLED_AT.format(installed.atOffset(ZoneOffset.UTC));
    }

    private Volume volume() {
        return jdbc.queryForObject("""
                SELECT
                  (SELECT COUNT(*) FROM servers WHERE deleted=0),
                  (SELECT COUNT(*) FROM project_nodes n
                     JOIN servers s ON s.id=n.server_id AND s.deleted=0),
                  (SELECT COUNT(*) FROM project_releases),
                  (SELECT COUNT(*) FROM project_artifacts),
                  (SELECT COUNT(*) FROM workspaces WHERE active=TRUE)
                """, (rs, row) -> new Volume(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5)));
    }

    private Assignments assignments() {
        String from = """
                 FROM project_nodes n
                 JOIN servers s ON s.id=n.server_id AND s.deleted=0
                """;
        long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class);
        List<Assignment> rows = jdbc.query("""
                SELECT n.project_id, n.server_id, n.environment
                """ + from + " ORDER BY n.server_id LIMIT " + (PAGE + 1),
                (rs, row) -> new Assignment(rs.getLong("project_id"), rs.getLong("server_id"),
                        rs.getString("environment")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new Assignments(total, truncated, rows);
    }

    private NodeClaims nodeClaims() {
        String from = " FROM servers WHERE deleted=0";
        long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class);
        List<NodeClaim> rows = jdbc.query("""
                SELECT id,
                  CASE
                    WHEN agent_token_revoked_at IS NOT NULL THEN 'revoked'
                    WHEN agent_token_hash IS NOT NULL THEN 'claimed'
                    ELSE 'unclaimed'
                  END AS claim
                """ + from + " ORDER BY id LIMIT " + (PAGE + 1),
                (rs, row) -> new NodeClaim(rs.getLong("id"), rs.getString("claim")));
        boolean truncated = rows.size() > PAGE;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, PAGE));
        }
        return new NodeClaims(total, truncated, rows);
    }

    private record SchemaMark(String version, String installedAt) {}
}
