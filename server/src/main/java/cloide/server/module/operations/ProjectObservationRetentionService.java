package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目运行观测保留策略：设置保留天数后，按主键游标有界分批清理过期的
 * {@code project_runtime_observations}。
 *
 * <p>只删除原始观测行；诊断草案起草时已把摘录冻结到
 * {@code project_alert_diagnoses.runtime_excerpt}，清理不触碰诊断草案表。没有设置策略的项目不清理。</p>
 */
// Note: 运行观测保留策略与已冻结诊断摘录保护见 .agents/notes/implemented/feature/2026-12-16-observation-retention.md
@Slf4j
@Service
public class ProjectObservationRetentionService {
    public record Retention(long projectId, Integer retentionDays, Long updatedBy, LocalDateTime updatedAt) { }
    public record Cleanup(int policies, int projectsCleaned, int observationsDeleted) { }

    private static final int MAX_RETENTION_DAYS = 3650;
    private static final int BATCH = 500;
    private static final int MAX_BATCHES_PER_PROJECT = 20;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;

    public ProjectObservationRetentionService(JdbcTemplate jdbc, ProjectAccess access, Clock clock) {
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
                INSERT INTO project_observation_retentions(project_id,retention_days,updated_by,updated_at)
                VALUES (?,?,?,?)
                ON DUPLICATE KEY UPDATE retention_days=?, updated_by=?, updated_at=?
                """, project, retentionDays, actor, now, retentionDays, actor, now);
        return read(project);
    }

    @Transactional
    public Retention clear(long project) {
        access.requireOwner(project);
        jdbc.update("DELETE FROM project_observation_retentions WHERE project_id=?", project);
        return new Retention(project, null, null, null);
    }

    /** 扫描所有设置了策略的项目，按主键游标分批删除过期观测，不改动已冻结的诊断摘录。 */
    public synchronized Cleanup cleanupExpired() {
        List<Policy> policies = jdbc.query("""
                SELECT project_id, retention_days FROM project_observation_retentions ORDER BY project_id
                """, (rs, row) -> new Policy(rs.getLong("project_id"), rs.getInt("retention_days")));
        int projectsCleaned = 0;
        int observationsDeleted = 0;
        LocalDateTime now = now();
        for (Policy policy : policies) {
            if (policy.days() < 1 || policy.days() > MAX_RETENTION_DAYS) {
                log.warn("observation retention policy skipped for project {}: invalid days {}",
                        policy.project(), policy.days());
                continue;
            }
            LocalDateTime cutoff = now.minusDays(policy.days());
            long cursor = 0;
            int projectDeleted = 0;
            for (int batch = 0; batch < MAX_BATCHES_PER_PROJECT; batch++) {
                List<Long> ids = jdbc.query("""
                        SELECT id FROM project_runtime_observations
                        WHERE project_id=? AND observed_at<? AND id>?
                        ORDER BY id LIMIT ?
                        """, (rs, row) -> rs.getLong("id"), policy.project(), cutoff, cursor, BATCH);
                if (ids.isEmpty()) break;
                String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
                Object[] arguments = new Object[ids.size() + 1];
                arguments[0] = policy.project();
                for (int index = 0; index < ids.size(); index++) {
                    arguments[index + 1] = ids.get(index);
                }
                // 先按条件选出本批主键再按主键集合删除，兼容 H2 与 MySQL 8.4 且不使用全表锁。
                int deleted = jdbc.update("DELETE FROM project_runtime_observations WHERE project_id=? AND id IN ("
                        + placeholders + ")", arguments);
                projectDeleted += deleted;
                cursor = ids.getLast();
                if (ids.size() < BATCH) break;
            }
            if (projectDeleted > 0) {
                projectsCleaned++;
                observationsDeleted += projectDeleted;
            }
        }
        return new Cleanup(policies.size(), projectsCleaned, observationsDeleted);
    }

    private Retention read(long project) {
        var rows = jdbc.query("""
                SELECT retention_days, updated_by, updated_at FROM project_observation_retentions WHERE project_id=?
                """, (rs, row) -> new Retention(project, rs.getInt("retention_days"), rs.getLong("updated_by"),
                rs.getObject("updated_at", LocalDateTime.class)), project);
        return rows.isEmpty() ? new Retention(project, null, null, null) : rows.getFirst();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record Policy(long project, int days) { }
}
