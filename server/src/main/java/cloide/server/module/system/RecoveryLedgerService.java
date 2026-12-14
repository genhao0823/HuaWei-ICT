package cloide.server.module.system;

import cloide.server.module.project.service.ProjectAccess;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 恢复模式放开派发前，给平台管理员看这份库里尚未收敛的作业和已撤销的节点令牌。
 * 只读当前数据库。Redis 会话、源库在快照之后的变更不在这里。
 */
@Service
public class RecoveryLedgerService {
    /** 每类最多返回的行数。总数仍完整，超出时 truncated 为 true。 */
    static final int PAGE = 32;
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final boolean recoveryMode;

    public RecoveryLedgerService(JdbcTemplate jdbc, ProjectAccess access,
            @Value("${cloide.engineering.recovery:false}") boolean recoveryMode) {
        this.jdbc = jdbc;
        this.access = access;
        this.recoveryMode = recoveryMode;
    }

    public record Item(String id, long projectId, long serverId, String status, String detail) {}

    public record Bucket(long total, boolean truncated, List<Item> items) {}

    public record TokenRevocations(long total, boolean truncated, List<Long> serverIds) {}

    public record Ledger(boolean recoveryMode, String coverage, TokenRevocations revokedAgentTokens,
            Bucket runs, Bucket releases, Bucket syncs, Bucket middlewareOperations, Bucket mergeRuns,
            Bucket codingTasks) {}

    public Ledger read() {
        access.requireAdmin();
        return new Ledger(recoveryMode, "database_only", revokedTokens(),
                open("project_runs", "job_id", "commit_sha",
                        "status IN ('dispatched','running','cancelling','uncertain')"),
                open("project_releases", "id", "CONCAT(environment,' ',service)",
                        "status IN ('queued','applying','uncertain')"),
                open("source_syncs", "sync_id", "commit_sha",
                        "status IN ('queued','preparing','transferring','verifying','cancelling','uncertain')"),
                open("project_middleware_operations", "operation_id", "action",
                        "status IN ('queued','accepted','uncertain')"),
                open("project_merge_runs", "id", "last_error",
                        "status IN ('awaiting_confirmation','syncing','queued','dispatched','paused')"),
                open("project_coding_tasks", "task_id", "repository",
                        "status IN ('queued','running','awaiting_approval','cancelling','uncertain')"));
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
}
