package cloide.server.module.job;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目作业日志保留策略：设置保留天数后，清理超过期限的终态作业分段日志。
 *
 * <p>只删除 {@code project_run_logs}，作业行、退出码和终态报告仍留在 {@code project_runs}。
 * 签收账本引用的合并运行对应作业日志永久保留，以满足签收原文仍留在作业上的要求。</p>
 */
// Note: 作业日志保留策略与签收保护见 .agents/notes/implemented/feature/2026-12-15-run-log-retention.md
@Slf4j
@Service
public class RunLogRetentionService {
    public record Retention(long projectId, Integer retentionDays, Long updatedBy, LocalDateTime updatedAt) { }
    public record Cleanup(int policies, int jobsCleaned, int logsDeleted) { }

    private static final int MAX_RETENTION_DAYS = 3650;
    private static final int BATCH = 100;
    private static final int MAX_BATCHES_PER_PROJECT = 20;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;

    public RunLogRetentionService(JdbcTemplate jdbc, ProjectAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    public Retention get(long project) {
        access.requireRead(project);
        return read(project);
    }

    @Transactional
    public Retention set(long project, Integer retentionDays) {
        access.requireOwner(project);
        if (retentionDays == null || retentionDays < 1 || retentionDays > MAX_RETENTION_DAYS) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        LocalDateTime now = now();
        long actor = access.principal().id();
        jdbc.update("""
                INSERT INTO project_run_log_retentions(project_id,retention_days,updated_by,updated_at)
                VALUES (?,?,?,?)
                ON DUPLICATE KEY UPDATE retention_days=?, updated_by=?, updated_at=?
                """, project, retentionDays, actor, now, retentionDays, actor, now);
        return read(project);
    }

    @Transactional
    public Retention clear(long project) {
        access.requireOwner(project);
        jdbc.update("DELETE FROM project_run_log_retentions WHERE project_id=?", project);
        return new Retention(project, null, null, null);
    }

    /** 扫描所有设置了策略的项目，删除过期终态作业的日志分段，跳过签收账本引用的作业。 */
    public synchronized Cleanup cleanupExpired() {
        List<Policy> policies = jdbc.query("""
                SELECT project_id, retention_days FROM project_run_log_retentions ORDER BY project_id
                """, (rs, row) -> new Policy(rs.getLong("project_id"), rs.getInt("retention_days")));
        int jobsCleaned = 0;
        int logsDeleted = 0;
        LocalDateTime now = now();
        for (Policy policy : policies) {
            if (policy.days() < 1 || policy.days() > MAX_RETENTION_DAYS) {
                log.warn("run log retention policy skipped for project {}: invalid days {}", policy.project(), policy.days());
                continue;
            }
            LocalDateTime cutoff = now.minusDays(policy.days());
            Set<String> protectedJobs = signedAcceptanceJobs(policy.project());
            long cursor = 0;
            for (int batch = 0; batch < MAX_BATCHES_PER_PROJECT; batch++) {
                var rows = jdbc.query("""
                        SELECT id, job_id FROM project_runs
                        WHERE project_id=? AND created_at<? AND id>?
                          AND status IN ('succeeded','failed','cancelled','uncertain')
                        ORDER BY id LIMIT ?
                        """, (rs, row) -> new Candidate(rs.getLong("id"), rs.getString("job_id")),
                        policy.project(), cutoff, cursor, BATCH);
                if (rows.isEmpty()) break;
                for (Candidate candidate : rows) {
                    cursor = candidate.id();
                    if (protectedJobs.contains(candidate.jobId())) continue;
                    int deleted = jdbc.update("DELETE FROM project_run_logs WHERE job_id=?", candidate.jobId());
                    if (deleted > 0) {
                        jobsCleaned++;
                        logsDeleted += deleted;
                    }
                }
            }
        }
        return new Cleanup(policies.size(), jobsCleaned, logsDeleted);
    }

    /** 签收记录锚定的合并运行对应的作业日志保留；尚未签收或已驳回的登记也保守保留。 */
    private Set<String> signedAcceptanceJobs(long project) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT r.job_id FROM project_acceptance_records a
                JOIN project_merge_runs r ON r.id=a.merge_run_id AND r.project_id=a.project_id
                WHERE a.project_id=? AND r.job_id IS NOT NULL
                """, String.class, project));
    }

    private Retention read(long project) {
        var rows = jdbc.query("""
                SELECT retention_days, updated_by, updated_at FROM project_run_log_retentions WHERE project_id=?
                """, (rs, row) -> new Retention(project, rs.getInt("retention_days"), rs.getLong("updated_by"),
                rs.getObject("updated_at", LocalDateTime.class)), project);
        return rows.isEmpty() ? new Retention(project, null, null, null) : rows.getFirst();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record Policy(long project, int days) { }
    private record Candidate(long id, String jobId) { }
}
