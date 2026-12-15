package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目制品保留策略：设置保留天数后，清理超过期限且没有被发布、生产授权或签收证据引用的制品。
 *
 * <p>保留策略按项目保存，没有设置过的项目不清理。制品字节按 SHA-256 共享，删除某条制品行后只有当
 * 所有项目都不再引用同一摘要时才删除字节；被引用的旧制品永久保留，直到引用它的历史本身被清理。</p>
 */
// Note: 制品保留策略与引用保护见 .agents/notes/implemented/architecture/2026-12-15-artifact-retention.md
@Slf4j
@Service
public class ArtifactRetentionService {
    public record Retention(long projectId, Integer retentionDays, Long updatedBy, LocalDateTime updatedAt) { }
    public record Cleanup(int policies, int artifactsDeleted, int blobsDeleted, int blobFailures) { }

    private static final int MAX_RETENTION_DAYS = 3650;
    private static final int BATCH = 100;
    private static final int MAX_BATCHES_PER_PROJECT = 20;
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ArtifactFiles files;
    private final Clock clock;

    public ArtifactRetentionService(JdbcTemplate jdbc, ProjectAccess access, ArtifactFiles files, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.files = files;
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
                INSERT INTO project_artifact_retentions(project_id,retention_days,updated_by,updated_at)
                VALUES (?,?,?,?)
                ON DUPLICATE KEY UPDATE retention_days=?, updated_by=?, updated_at=?
                """, project, retentionDays, actor, now, retentionDays, actor, now);
        return read(project);
    }

    @Transactional
    public Retention clear(long project) {
        access.requireOwner(project);
        jdbc.update("DELETE FROM project_artifact_retentions WHERE project_id=?", project);
        return new Retention(project, null, null, null);
    }

    /** 扫描所有设置了策略的项目，删除过期且未被引用的制品行，没有其他行引用同一字节时再删除内容。 */
    public Cleanup cleanupExpired() {
        List<Policy> policies = jdbc.query("""
                SELECT project_id, retention_days FROM project_artifact_retentions
                ORDER BY project_id
                """, (rs, row) -> new Policy(rs.getLong("project_id"), rs.getInt("retention_days")));
        int artifactsDeleted = 0;
        int blobsDeleted = 0;
        int blobFailures = 0;
        LocalDateTime now = now();
        jdbc.update("DELETE FROM artifact_digest_locks WHERE locked_until < ?", now.minusHours(1));
        for (Policy policy : policies) {
            if (policy.days() < 1 || policy.days() > MAX_RETENTION_DAYS) {
                log.warn("artifact retention policy skipped for project {}: invalid days {}", policy.project(), policy.days());
                continue;
            }
            LocalDateTime cutoff = now.minusDays(policy.days());
            Set<String> evidenceRefs = signedEvidenceRefs(policy.project());
            String cursor = "";
            for (int batch = 0; batch < MAX_BATCHES_PER_PROJECT; batch++) {
                var rows = jdbc.query("""
                        SELECT a.id, a.sha256 FROM project_artifacts a
                        WHERE a.project_id=? AND a.created_at < ? AND a.id > ?
                          AND NOT EXISTS (SELECT 1 FROM project_releases r
                              WHERE r.project_id=a.project_id AND r.artifact_id=a.id)
                          AND NOT EXISTS (SELECT 1 FROM release_authorizations z
                              WHERE z.project_id=a.project_id AND z.artifact_id=a.id)
                        ORDER BY a.id LIMIT ?
                        """, (rs, row) -> new Candidate(rs.getString("id"), rs.getString("sha256")),
                        policy.project(), cutoff, cursor, BATCH);
                if (rows.isEmpty()) {
                    break;
                }
                for (Candidate candidate : rows) {
                    cursor = candidate.id();
                    if (evidenceRefs.contains(candidate.id())) {
                        continue;
                    }
                    Removal removal = remove(policy.project(), candidate);
                    if (removal.rowDeleted()) {
                        artifactsDeleted++;
                    }
                    if (removal.blobDeleted()) {
                        blobsDeleted++;
                    }
                    if (removal.blobFailed()) {
                        blobFailures++;
                    }
                }
            }
        }
        return new Cleanup(policies.size(), artifactsDeleted, blobsDeleted, blobFailures);
    }

    private Removal remove(long project, Candidate candidate) {
        try {
            return ArtifactBlobLocks.call(jdbc, clock, candidate.sha256(), () -> {
                int removed = jdbc.update("DELETE FROM project_artifacts WHERE project_id=? AND id=?",
                        project, candidate.id());
                if (removed != 1) {
                    return new Removal(false, false, false);
                }
                Integer remaining = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM project_artifacts WHERE sha256=?", Integer.class, candidate.sha256());
                if (remaining != null && remaining > 0) {
                    return new Removal(true, false, false);
                }
                try {
                    files.delete(candidate.sha256());
                    return new Removal(true, true, false);
                } catch (IOException failed) {
                    log.warn("artifact blob {} could not be deleted after removing row {}", candidate.sha256(),
                            candidate.id(), failed);
                    return new Removal(true, false, true);
                }
            });
        } catch (IOException impossible) {
            log.warn("artifact blob lock failed for row {}", candidate.id(), impossible);
            return new Removal(false, false, true);
        }
    }

    /** 签收记录里的证据 JSON 是冻结的，其中出现的制品 UUID 视为仍被引用。 */
    private Set<String> signedEvidenceRefs(long project) {
        var evidence = jdbc.queryForList("""
                SELECT evidence_json FROM project_acceptance_records
                WHERE project_id=? AND evidence_json IS NOT NULL
                """, String.class, project);
        Set<String> refs = new HashSet<>();
        for (String json : evidence) {
            Matcher matcher = UUID_TEXT.matcher(json);
            while (matcher.find()) {
                refs.add(matcher.group().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return refs;
    }

    private Retention read(long project) {
        var rows = jdbc.query("""
                SELECT retention_days, updated_by, updated_at FROM project_artifact_retentions
                WHERE project_id=?
                """, (rs, row) -> new Retention(project, rs.getInt("retention_days"),
                rs.getLong("updated_by"), rs.getObject("updated_at", LocalDateTime.class)), project);
        return rows.isEmpty() ? new Retention(project, null, null, null) : rows.getFirst();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record Policy(long project, int days) { }
    private record Candidate(String id, String sha256) { }
    private record Removal(boolean rowDeleted, boolean blobDeleted, boolean blobFailed) { }
}
