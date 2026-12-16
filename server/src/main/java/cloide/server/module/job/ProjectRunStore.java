package cloide.server.module.job;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.server.service.ServerDrains;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@RequiredArgsConstructor
class ProjectRunStore {
    private final JdbcTemplate jdbc;
    private static final String COLUMNS = """
            SELECT job_id, project_id, server_id, created_by, repository, commit_sha, snapshot_id,
                   status, exit_code, output, created_at, cancel_reason, action_version, parameter_digest,
                   deadline_at, environment
                   FROM project_runs
            """;
    private static final RowMapper<ProjectRun> ROW = (rs, row) -> new ProjectRun(
            rs.getString("job_id"), rs.getLong("project_id"), rs.getLong("server_id"),
            rs.getLong("created_by"), rs.getString("repository"), rs.getString("commit_sha"),
            rs.getString("snapshot_id"),
            rs.getString("status"), rs.getObject("exit_code", Integer.class), rs.getString("output"),
            rs.getObject("created_at", LocalDateTime.class).atOffset(ZoneOffset.UTC),
            rs.getString("cancel_reason"), rs.getInt("action_version"), rs.getString("parameter_digest"),
            rs.getObject("deadline_at", LocalDateTime.class) == null ? null
                    : rs.getObject("deadline_at", LocalDateTime.class).atOffset(ZoneOffset.UTC),
            rs.getString("environment"));

    ProjectRun insertOrRead(String jobId, long projectId, long operatorId, RunRequest request, LocalDateTime now,
            int actionVersion, String digest, LocalDateTime deadlineAt) {
        String environment = environmentOf(projectId, request.serverId());
        // 锁住这个环境的全部分配。只锁目标节点的话，两个节点并发时都数不到对方，会一起放进来。
        List<Long> nodes = jdbc.query("""
                SELECT server_id FROM project_nodes
                WHERE project_id = ? AND environment = ?
                ORDER BY server_id FOR UPDATE
                """, (rs, row) -> rs.getLong("server_id"), projectId, environment);
        if (!nodes.contains(request.serverId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        ProjectRun existing = findRequest(projectId, operatorId, request.requestId().toString(), true);
        if (existing != null) {
            return existing;
        }
        // 加锁后要用当前读计数：默认的 REPEATABLE READ 一致性读快照可能建立在等锁之前，看不到刚提交的作业。
        int open = countOpenForUpdate(projectId, environment);
        Stored quota = storedQuota(projectId, environment);
        int maxOpen = quota == null ? ProjectRun.OPEN_QUOTA : quota.maxOpen();
        if (open >= maxOpen) {
            throw new BusinessException(ErrorCode.JOB_QUOTA_REACHED);
        }
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, snapshot_id,
                   status, created_at, action_version, parameter_digest, deadline_at, environment)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'queued', ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE id = id
                """, jobId, request.requestId().toString(), projectId, operatorId, request.serverId(),
                request.repository(), request.commitSha(), request.snapshotId(), now, actionVersion, digest,
                deadlineAt, environment);
        return jdbc.queryForObject(COLUMNS + " WHERE project_id = ? AND created_by = ? AND request_id = ?",
                ROW, projectId, operatorId, request.requestId().toString());
    }

    private String environmentOf(long projectId, long serverId) {
        return jdbc.query("""
                SELECT environment FROM project_nodes WHERE server_id = ? AND project_id = ?
                """, (rs, row) -> rs.getString("environment"), serverId, projectId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    }

    private ProjectRun findRequest(long projectId, long operatorId, String requestId, boolean lock) {
        List<ProjectRun> rows = jdbc.query(COLUMNS + " WHERE project_id = ? AND created_by = ? AND request_id = ?"
                + (lock ? " FOR UPDATE" : ""), ROW, projectId, operatorId, requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private record Stored(int maxOpen, long updatedBy, LocalDateTime updatedAt) { }

    private Stored storedQuota(long projectId, String environment) {
        return jdbc.query("""
                SELECT max_open, updated_by, updated_at FROM project_job_quotas
                WHERE project_id = ? AND environment = ?
                """, (rs, row) -> new Stored(rs.getInt("max_open"), rs.getLong("updated_by"),
                        rs.getObject("updated_at", LocalDateTime.class)), projectId, environment)
                .stream().findFirst().orElse(null);
    }

    private int countOpen(long projectId, String environment) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_runs
                WHERE project_id = ? AND environment = ?
                  AND status IN ('queued','dispatched','running','cancelling')
                """, Integer.class, projectId, environment);
        return count == null ? 0 : count;
    }

    private int countOpenForUpdate(long projectId, String environment) {
        return jdbc.query("""
                SELECT id FROM project_runs
                WHERE project_id = ? AND environment = ?
                  AND status IN ('queued','dispatched','running','cancelling')
                FOR UPDATE
                """, (rs, row) -> rs.getLong("id"), projectId, environment).size();
    }

    JobQuota quota(long projectId, String environment) {
        return quotaView(projectId, environment, 0, countOpen(projectId, environment),
                storedQuota(projectId, environment));
    }

    private JobQuota quotaView(long projectId, String environment, int maxOpen, int open, Stored quota) {
        int limit = maxOpen > 0 ? maxOpen : quota == null ? ProjectRun.OPEN_QUOTA : quota.maxOpen();
        return new JobQuota(projectId, environment, limit, open, quota == null ? "default" : "custom",
                quota == null ? null : quota.updatedBy(),
                quota == null ? null : quota.updatedAt().atOffset(ZoneOffset.UTC));
    }

    /**
     * 写下这个环境的配额。数值没变时保留原来的人和更新时间。
     * 把上限改到比当前未终态还小，不取消已经在队列里的作业，只是不再接收新的。
     */
    JobQuota saveQuota(long projectId, String environment, int maxOpen, long userId, LocalDateTime now) {
        Stored existing = storedQuota(projectId, environment);
        if (existing != null && existing.maxOpen() == maxOpen) {
            return quotaView(projectId, environment, maxOpen, countOpen(projectId, environment), existing);
        }
        jdbc.update("""
                INSERT INTO project_job_quotas (project_id, environment, max_open, updated_by, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE max_open = ?, updated_by = ?, updated_at = ?
                """, projectId, environment, maxOpen, userId, now, maxOpen, userId, now);
        return quota(projectId, environment);
    }

    List<ProjectRun> list(long projectId) {
        return jdbc.query(COLUMNS + " WHERE project_id = ? ORDER BY id DESC LIMIT 50", ROW, projectId);
    }

    ProjectRun read(long projectId, String jobId) {
        return required(jdbc.query(COLUMNS + " WHERE project_id = ? AND job_id = ?", ROW, projectId, jobId));
    }

    ProjectRun lockForProject(long projectId, String jobId) {
        return required(jdbc.query(COLUMNS + " WHERE project_id = ? AND job_id = ? FOR UPDATE", ROW, projectId, jobId));
    }

    ProjectRun lockForNode(long serverId, String jobId) {
        return required(jdbc.query(COLUMNS + " WHERE server_id = ? AND job_id = ? FOR UPDATE", ROW, serverId, jobId));
    }

    boolean draining(long serverId) {
        return ServerDrains.active(jdbc, serverId);
    }

    Optional<ProjectRun> lockNext(long serverId) {
        // 一个节点串行执行。尚未确认的旧作业先于更新的排队作业，重发沿用原 job_id。
        Optional<ProjectRun> candidate = jdbc.query(COLUMNS + """
                WHERE server_id = ? AND status IN ('queued','dispatched','running','cancelling')
                ORDER BY id LIMIT 1 FOR UPDATE
                """, ROW, serverId).stream().findFirst();
        if (candidate.isEmpty() || candidate.get().environment() == null || candidate.get().environment().isBlank()) {
            return candidate;
        }
        // 同一项目、同一环境里更早的未终态作业还在时，这个节点先不派发。环境在创建时冻结，
        // 后来把节点改派到别的环境，也不改变这笔作业排在哪条队列。迁移前没有环境的作业不参加。
        ProjectRun run = candidate.get();
        boolean blocked = !jdbc.query("""
                SELECT id FROM project_runs
                WHERE project_id = ? AND environment = ? AND status IN ('queued','dispatched','running','cancelling')
                  AND id < (SELECT id FROM project_runs WHERE job_id = ?)
                ORDER BY id LIMIT 1 FOR UPDATE
                """, (rs, row) -> rs.getLong("id"), run.projectId(), run.environment(), run.jobId()).isEmpty();
        return blocked ? Optional.empty() : candidate;
    }

    void status(String jobId, String status) {
        jdbc.update("UPDATE project_runs SET status = ? WHERE job_id = ?", status, jobId);
    }

    /** 服务端自动请求取消时连同原因一起写入；用户取消走不带原因的重载。 */
    void status(String jobId, String status, String cancelReason) {
        jdbc.update("UPDATE project_runs SET status = ?, cancel_reason = ? WHERE job_id = ?",
                status, cancelReason, jobId);
    }

    /**
     * 取消过了截止时间仍未派发的排队作业。节点离线时 next() 不会运行，这些作业没有别的路径收敛。
     * 从未派发的作业不可能已经启动进程，所以到截止时间就可以直接取消。
     * 语句按当前读判定状态：与 next() 的行锁撞上时，等对方提交后看到它已派发，就不会再取消。
     */
    void cancelExpiredQueued(LocalDateTime deadlineCutoff, LocalDateTime createdCutoff, LocalDateTime recordedAt) {
        // 状态和事件放进同一个事务。已冻结截止时间的作业按 deadline_at；迁移前的空值仍看创建时间。
        inTransaction(() -> {
            jdbc.update("""
                    UPDATE project_runs SET status = 'cancelled', cancel_reason = ?
                    WHERE status = 'queued' AND (
                      (deadline_at IS NOT NULL AND deadline_at <= ?)
                      OR (deadline_at IS NULL AND created_at <= ?)
                    )
                    """, ProjectRun.CANCEL_DEADLINE_EXCEEDED, deadlineCutoff, createdCutoff);
            recordSweep("cancelled", ProjectRun.CANCEL_DEADLINE_EXCEEDED, recordedAt, """
                    r.status = 'cancelled' AND r.cancel_reason = ? AND (
                      (r.deadline_at IS NOT NULL AND r.deadline_at <= ?)
                      OR (r.deadline_at IS NULL AND r.created_at <= ?)
                    )
                    """, ProjectRun.CANCEL_DEADLINE_EXCEEDED, deadlineCutoff, createdCutoff);
        });
    }

    void complete(String jobId, String status, int exitCode, String output) {
        jdbc.update("UPDATE project_runs SET status = ?, exit_code = ?, output = ? WHERE job_id = ?",
                status, exitCode, output, jobId);
    }

    void expireStale(LocalDateTime deadlineBefore, LocalDateTime createdBefore, LocalDateTime recordedAt) {
        // 服务端超时兜底：宽限期后仍未收敛的活跃作业转 uncertain 终态，节点回归后仍可被真实回执覆盖核实。
        inTransaction(() -> {
            jdbc.update("""
                    UPDATE project_runs SET status = 'uncertain'
                    WHERE status IN ('dispatched','running','cancelling') AND (
                      (deadline_at IS NOT NULL AND deadline_at < ?)
                      OR (deadline_at IS NULL AND created_at < ?)
                    )
                    """, deadlineBefore, createdBefore);
            recordSweep("uncertain", "", recordedAt, """
                    r.status = 'uncertain' AND (
                      (r.deadline_at IS NOT NULL AND r.deadline_at < ?)
                      OR (r.deadline_at IS NULL AND r.created_at < ?)
                    )
                    """, deadlineBefore, createdBefore);
        });
    }

    public record LogLine(int seq, String text) { }

    List<LogLine> logs(String jobId, int after) {
        return jdbc.query("""
                SELECT seq, log_text FROM project_run_logs WHERE job_id = ? AND seq > ? ORDER BY seq LIMIT 100
                """, (rs, n) -> new LogLine(rs.getInt("seq"), rs.getString("log_text")), jobId, after);
    }

    List<LogLine> logsIncremental(String jobId, int after) {
        return jdbc.query("""
                SELECT seq, log_text FROM project_run_logs
                WHERE job_id = ? AND seq > ? ORDER BY seq LIMIT 64
                """, (rs, n) -> new LogLine(rs.getInt("seq"), rs.getString("log_text")), jobId, after);
    }

    void append(String jobId, int seq, String text) {
        jdbc.update("INSERT INTO project_run_logs (job_id, seq, log_text) VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE seq = seq",
                jobId, seq, text);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record RunStep(String stepKey, String phase, String detail, OffsetDateTime recordedAt) { }

    private static final RowMapper<RunStep> STEP = (rs, n) -> new RunStep(
            rs.getString("step_key"), rs.getString("phase"), rs.getString("detail"),
            rs.getObject("recorded_at", LocalDateTime.class).atOffset(ZoneOffset.UTC));

    List<RunStep> steps(String jobId) {
        return jdbc.query("""
                SELECT step_key, phase, detail, recorded_at FROM project_run_steps
                WHERE job_id = ? ORDER BY recorded_at, step_key LIMIT 32
                """, STEP, jobId);
    }

    Optional<RunStep> findStep(String jobId, String stepKey) {
        return jdbc.query("""
                SELECT step_key, phase, detail, recorded_at FROM project_run_steps
                WHERE job_id = ? AND step_key = ?
                """, STEP, jobId, stepKey).stream().findFirst();
    }

    int countSteps(String jobId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM project_run_steps WHERE job_id = ?", Integer.class, jobId);
        return count == null ? 0 : count;
    }

    void insertStep(String jobId, String stepKey, String phase, String detail, LocalDateTime recordedAt) {
        jdbc.update("""
                INSERT INTO project_run_steps (job_id, step_key, phase, detail, recorded_at) VALUES (?, ?, ?, ?, ?)
                """, jobId, stepKey, phase, detail, recordedAt);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record RunEvent(int seq, String kind, String detail, OffsetDateTime recordedAt) { }

    private static final RowMapper<RunEvent> EVENT = (rs, n) -> new RunEvent(
            rs.getInt("seq"), rs.getString("kind"), rs.getString("detail"),
            rs.getObject("recorded_at", LocalDateTime.class).atOffset(ZoneOffset.UTC));

    List<RunEvent> events(String jobId) {
        return jdbc.query("""
                SELECT seq, kind, detail, recorded_at FROM project_run_events
                WHERE job_id = ? ORDER BY seq LIMIT 32
                """, EVENT, jobId);
    }

    List<RunEvent> eventsIncremental(String jobId, long after) {
        return jdbc.query("""
                SELECT seq, kind, detail, recorded_at FROM project_run_events
                WHERE job_id = ? AND seq > ? ORDER BY seq LIMIT 64
                """, EVENT, jobId, after);
    }

    /**
     * 序号取自派生表，这样第一笔也能插入，并且避开 MySQL 不允许 INSERT 的子查询直接读目标表。
     */
    void appendEvent(String jobId, String kind, String detail, LocalDateTime recordedAt) {
        jdbc.update("""
                INSERT INTO project_run_events (job_id, seq, kind, detail, recorded_at)
                SELECT ?, COALESCE(latest.seq, 0) + 1, ?, ?, ?
                FROM (SELECT MAX(seq) AS seq FROM project_run_events WHERE job_id = ?) latest
                """, jobId, kind, detail, recordedAt, jobId);
    }

    private void inTransaction(Runnable action) {
        new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                .executeWithoutResult(status -> action.run());
    }

    private void recordSweep(String kind, String detail, LocalDateTime recordedAt, String where, Object... whereArgs) {
        Object[] args = new Object[3 + whereArgs.length + 2];
        args[0] = kind;
        args[1] = detail;
        args[2] = recordedAt;
        System.arraycopy(whereArgs, 0, args, 3, whereArgs.length);
        args[args.length - 2] = kind;
        args[args.length - 1] = detail;
        jdbc.update("""
                INSERT INTO project_run_events (job_id, seq, kind, detail, recorded_at)
                SELECT r.job_id, COALESCE(latest.seq, 0) + 1, ?, ?, ?
                FROM project_runs r
                LEFT JOIN (
                    SELECT job_id, MAX(seq) AS seq FROM project_run_events GROUP BY job_id
                ) latest ON latest.job_id = r.job_id
                WHERE %s
                  AND NOT EXISTS (
                    SELECT 1 FROM project_run_events e
                    WHERE e.job_id = r.job_id AND e.kind = ? AND e.detail = ?
                  )
                """.formatted(where), args);
    }

    /**
     * 取得或续上该节点的派发租约。别的实例还没到期时返回 false，不改它的到期时间。
     * 插入用空更新占住主键，再锁行决定谁持有，避免两个实例同时认为自己拿到了租约。
     */
    boolean claimDispatchLease(long serverId, String holder, LocalDateTime until, LocalDateTime now) {
        if (holder == null || holder.isBlank() || holder.length() > 36) {
            return false;
        }
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id, holder, leased_until)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE server_id = server_id
                """, serverId, holder, until);
        record Lease(String holder, LocalDateTime until) { }
        Lease lease = jdbc.query("""
                SELECT holder, leased_until FROM node_dispatch_leases WHERE server_id = ? FOR UPDATE
                """, (rs, n) -> new Lease(rs.getString("holder"),
                        rs.getObject("leased_until", LocalDateTime.class)), serverId).getFirst();
        if (!lease.holder.equals(holder) && lease.until.isAfter(now)) {
            return false;
        }
        jdbc.update("UPDATE node_dispatch_leases SET holder = ?, leased_until = ? WHERE server_id = ?",
                holder, until, serverId);
        return true;
    }

    private static ProjectRun required(List<ProjectRun> rows) {
        return rows.stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
