package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.project.service.ProjectAccess;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 多节点滚动发布批次：按 position 逐台调用既有 {@link ReleaseService#deploy} 下发，所有节点共用同一制品、
 * 迁移声明、配置版本和投递链接；任一节点失败或待核实即自动止损，不再向后续节点派发。
 */
@Service
public class ReleaseBatchService {
    public record Create(@NotNull UUID requestId, @NotNull UUID artifactId,
            @NotNull @Pattern(regexp="[a-z][a-z0-9-]{0,62}") String service,
            @NotEmpty @Size(max=32) List<@NotNull @Positive Long> serverIds,
            @Pattern(regexp="none|expand|contract") String migration, UUID configVersionId,
            @Pattern(regexp="http|consumer") String delivery) { }
    public record Target(long serverId, int position, String status, String releaseId, String releaseStatus,
            Long releaseGeneration, LocalDateTime startedAt, LocalDateTime finishedAt) { }
    public record Batch(String id, long projectId, String environment, String service, String artifactId,
            String migrationPhase, String configVersionId, String delivery, String status, String haltReason,
            long requestedBy, LocalDateTime createdAt, LocalDateTime finishedAt, List<Target> targets) { }
    /** reason 为 batch_already_active：同项目、环境、服务和投递链接已有活动批次。 */
    public record BatchConflict(String activeBatchId, String reason) { }
    /** reason 为 target_release_inflight：当前节点发布尚未进入终态，不能推进下一台。 */
    public record TargetInflight(long serverId, String releaseId, String releaseStatus, String reason) { }

    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Set<String> ENVIRONMENTS = Set.of("dev", "test", "prod");
    private static final Set<String> MIGRATIONS = Set.of("none", "expand", "contract");
    private static final Set<String> DELIVERIES = Set.of("http", "consumer");
    private static final Set<String> BATCH_STATUSES = Set.of("active", "completed", "halted", "cancelled");
    private static final String SEARCH = """
            SELECT id, request_id, project_id, environment, service, artifact_id, migration_phase,
                   config_version_id, delivery, status, halt_reason, requested_by, created_at, finished_at
            FROM project_release_batches
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ArtifactService artifacts;
    private final ReleaseService releases;
    private final Clock clock;
    private final AppProperties properties;

    @Autowired
    public ReleaseBatchService(JdbcTemplate jdbc, ProjectAccess access, ArtifactService artifacts,
            ReleaseService releases, Clock clock, AppProperties properties) {
        this.jdbc = jdbc;
        this.access = access;
        this.artifacts = artifacts;
        this.releases = releases;
        this.clock = clock;
        this.properties = properties;
    }

    public ReleaseBatchService(JdbcTemplate jdbc, ProjectAccess access, ArtifactService artifacts,
            ReleaseService releases, Clock clock) {
        this(jdbc, access, artifacts, releases, clock, new AppProperties());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch create(long project, String env, Create request) {
        validateCreate(env, request);
        String phase = migrationPhase(request.migration());
        String delivery = deliveryOf(request.delivery());
        requireRelease(project, env);
        requireNotRecovering();
        String artifactId = request.artifactId().toString();
        artifacts.find(project, artifactId);
        long user = access.principal().id();
        var existing = findRequest(project, user, request.requestId().toString());
        if (existing != null) {
            return replay(existing, env, request, artifactId, phase, delivery);
        }
        lockTarget(project, env, request.service());
        // 取得作用域串行锁后再查一次，避免同请求并发时误报作用域冲突。
        var raced = findRequest(project, user, request.requestId().toString());
        if (raced != null) {
            return replay(raced, env, request, artifactId, phase, delivery);
        }
        var active = jdbc.queryForList("""
                SELECT id FROM project_release_batches
                WHERE project_id=? AND environment=? AND service=? AND delivery=? AND status='active'
                ORDER BY created_at,id LIMIT 1
                """, String.class, project, env, request.service(), delivery);
        if (!active.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new BatchConflict(active.getFirst(), "batch_already_active"));
        }
        for (Long server : request.serverIds()) {
            if (!assigned(project, env, server)) throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        String id = UUID.randomUUID().toString();
        LocalDateTime createdAt = now();
        try {
            jdbc.update("""
                    INSERT INTO project_release_batches
                      (id,request_id,project_id,environment,service,artifact_id,migration_phase,config_version_id,
                       delivery,status,halt_reason,requested_by,created_at,finished_at)
                    VALUES (?,?,?,?,?,?,?,?,?,'active',NULL,?,?,NULL)
                    """, id, request.requestId().toString(), project, env, request.service(), artifactId, phase,
                    request.configVersionId() == null ? null : request.configVersionId().toString(), delivery, user,
                    createdAt);
        } catch (DuplicateKeyException duplicate) {
            var winner = findRequest(project, user, request.requestId().toString());
            if (winner == null) throw conflict();
            return replay(winner, env, request, artifactId, phase, delivery);
        }
        for (int i = 0; i < request.serverIds().size(); i++) {
            jdbc.update("""
                    INSERT INTO project_release_batch_targets(batch_id,server_id,position,status)
                    VALUES (?,?,?,'pending')
                    """, id, request.serverIds().get(i), i + 1);
        }
        // 第 1 台必须立即通过既有发布门禁；任一校验拒绝都让整笔事务回滚，不留下空批次。
        long first = request.serverIds().getFirst();
        var release = releases.deploy(project, env, deployRequest(id, first, request.artifactId(), request.service(),
                phase, request.configVersionId(), delivery));
        jdbc.update("""
                UPDATE project_release_batch_targets SET status='deploying', release_id=?, started_at=?
                WHERE batch_id=? AND server_id=?
                """, release.id(), now(), id, first);
        return view(readBatch(project, env, id));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch advance(long project, String env, UUID batchId) {
        requireRelease(project, env);
        requireNotRecovering();
        Row batch = lockBatch(project, env, batchId);
        if (!"active".equals(batch.status())) throw conflict();
        var targets = targetRows(batch.id());
        TargetRow current = targets.stream().filter(target -> "deploying".equals(target.status())).findFirst()
                .orElseThrow(ReleaseBatchService::conflict);
        String releaseStatus = releaseStatus(project, env, current.releaseId(), true);
        if (releaseStatus == null) throw conflict();
        if ("queued".equals(releaseStatus) || "applying".equals(releaseStatus)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new TargetInflight(current.serverId(), current.releaseId(), releaseStatus,
                            "target_release_inflight"));
        }
        LocalDateTime now = now();
        if ("failed".equals(releaseStatus) || "uncertain".equals(releaseStatus)
                || "cancelled".equals(releaseStatus)) {
            jdbc.update("""
                    UPDATE project_release_batch_targets SET status=?, finished_at=?
                    WHERE batch_id=? AND server_id=?
                    """, releaseStatus, now, batch.id(), current.serverId());
            jdbc.update("""
                    UPDATE project_release_batch_targets SET status='cancelled', finished_at=?
                    WHERE batch_id=? AND status='pending'
                    """, now, batch.id());
            String reason = "target_" + releaseStatus + ":server=" + current.serverId();
            jdbc.update("""
                    UPDATE project_release_batches SET status='halted', halt_reason=?, finished_at=?
                    WHERE id=?
                    """, reason, now, batch.id());
            return view(readBatch(project, env, batch.id()));
        }
        if (!"healthy".equals(releaseStatus)) throw conflict();
        jdbc.update("""
                UPDATE project_release_batch_targets SET status='healthy', finished_at=?
                WHERE batch_id=? AND server_id=?
                """, now, batch.id(), current.serverId());
        TargetRow next = targets.stream().filter(target -> "pending".equals(target.status()))
                .min(Comparator.comparingInt(TargetRow::position)).orElse(null);
        if (next == null) {
            jdbc.update("UPDATE project_release_batches SET status='completed', finished_at=? WHERE id=?",
                    now, batch.id());
            return view(readBatch(project, env, batch.id()));
        }
        if (!assigned(project, env, next.serverId())) throw new BusinessException(ErrorCode.FORBIDDEN);
        var release = releases.deploy(project, env, deployRequest(batch.id(), next.serverId(),
                UUID.fromString(batch.artifactId()), batch.service(), batch.migrationPhase(),
                batch.configVersionId() == null ? null : UUID.fromString(batch.configVersionId()),
                batch.delivery()));
        jdbc.update("""
                UPDATE project_release_batch_targets SET status='deploying', release_id=?, started_at=?
                WHERE batch_id=? AND server_id=?
                """, release.id(), now, batch.id(), next.serverId());
        return view(readBatch(project, env, batch.id()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch cancel(long project, String env, UUID batchId) {
        requireRelease(project, env);
        Row batch = lockBatch(project, env, batchId);
        if ("cancelled".equals(batch.status())) return view(batch);
        if (!"active".equals(batch.status())) throw conflict();
        var targets = targetRows(batch.id());
        TargetRow current = targets.stream().filter(target -> "deploying".equals(target.status())).findFirst()
                .orElse(null);
        LocalDateTime now = now();
        if (current != null) {
            String releaseStatus = releaseStatus(project, env, current.releaseId(), true);
            if ("queued".equals(releaseStatus) || "uncertain".equals(releaseStatus)) {
                releases.cancel(project, env, current.releaseId());
                markTarget(batch.id(), current.serverId(), "cancelled", now);
            } else if ("healthy".equals(releaseStatus)) {
                markTarget(batch.id(), current.serverId(), "healthy", now);
            } else if ("failed".equals(releaseStatus) || "cancelled".equals(releaseStatus)) {
                markTarget(batch.id(), current.serverId(), releaseStatus, now);
            } else {
                // applying 表示节点已认领并正在切换，底层发布继续由节点回报收敛；该目标与后续节点不再推进。
                markTarget(batch.id(), current.serverId(), "cancelled", now);
            }
        }
        jdbc.update("""
                UPDATE project_release_batch_targets SET status='cancelled', finished_at=?
                WHERE batch_id=? AND status='pending'
                """, now, batch.id());
        jdbc.update("UPDATE project_release_batches SET status='cancelled', finished_at=? WHERE id=?",
                now, batch.id());
        return view(readBatch(project, env, batch.id()));
    }

    public Batch get(long project, String env, UUID batchId) {
        access.requireRead(project);
        requireEnvironment(env);
        if (batchId == null) throw missing();
        return view(readBatch(project, env, batchId.toString()));
    }

    public List<Batch> list(long project, String env, String service, String status) {
        access.requireRead(project);
        requireEnvironment(env);
        String serviceFilter = service == null || service.isBlank() ? null : service;
        if (serviceFilter != null && !NAME.matcher(serviceFilter).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String statusFilter = status == null || status.isBlank() ? null : status;
        if (statusFilter != null && !BATCH_STATUSES.contains(statusFilter)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        StringBuilder sql = new StringBuilder(SEARCH).append(" WHERE project_id=? AND environment=?");
        var args = new ArrayList<Object>();
        args.add(project);
        args.add(env);
        if (serviceFilter != null) {
            sql.append(" AND service=?");
            args.add(serviceFilter);
        }
        if (statusFilter != null) {
            sql.append(" AND status=?");
            args.add(statusFilter);
        }
        sql.append(" ORDER BY created_at DESC,id DESC LIMIT 20");
        var rows = jdbc.query(sql.toString(), (rs, row) -> mapRow(rs), args.toArray());
        return rows.stream().map(this::view).toList();
    }

    static UUID targetRequestId(String batchId, long serverId) {
        return UUID.nameUUIDFromBytes((batchId + ":" + serverId).getBytes(StandardCharsets.UTF_8));
    }

    private void lockTarget(long project, String env, String service) {
        jdbc.update("""
                INSERT INTO release_targets(project_id,environment,service) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE generation=generation
                """, project, env, service);
        jdbc.queryForObject("""
                SELECT generation FROM release_targets WHERE project_id=? AND environment=? AND service=? FOR UPDATE
                """, Long.class, project, env, service);
    }

    private Batch replay(Row stored, String env, Create request, String artifactId, String phase, String delivery) {
        String configVersionId = request.configVersionId() == null ? null : request.configVersionId().toString();
        if (!env.equals(stored.environment()) || !request.service().equals(stored.service())
                || !artifactId.equals(stored.artifactId()) || !phase.equals(stored.migrationPhase())
                || !Objects.equals(configVersionId, stored.configVersionId())
                || !delivery.equals(stored.delivery())
                || !targetServerIds(stored.id()).equals(request.serverIds())) {
            throw conflict();
        }
        return view(stored);
    }

    private ReleaseService.Deploy deployRequest(String batchId, long serverId, UUID artifactId, String service,
            String migrationPhase, UUID configVersionId, String delivery) {
        return new ReleaseService.Deploy(targetRequestId(batchId, serverId), artifactId, serverId, service,
                migrationPhase, configVersionId, delivery);
    }

    private Row readBatch(long project, String env, String id) {
        return jdbc.query(SEARCH + " WHERE project_id=? AND environment=? AND id=?", (rs, row) -> mapRow(rs),
                project, env, id).stream().findFirst().orElseThrow(ReleaseBatchService::missing);
    }

    private Row lockBatch(long project, String env, UUID id) {
        if (id == null) throw missing();
        return jdbc.query(SEARCH + " WHERE project_id=? AND environment=? AND id=? FOR UPDATE",
                (rs, row) -> mapRow(rs), project, env, id.toString()).stream().findFirst()
                .orElseThrow(ReleaseBatchService::missing);
    }

    private Row mapRow(ResultSet rs) throws SQLException {
        return new Row(rs.getString("id"), rs.getLong("project_id"), rs.getString("environment"),
                rs.getString("service"), rs.getString("artifact_id"), rs.getString("migration_phase"),
                rs.getString("config_version_id"), rs.getString("delivery"), rs.getString("status"),
                rs.getString("halt_reason"), rs.getLong("requested_by"),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("finished_at", LocalDateTime.class));
    }

    private Batch view(Row row) {
        return new Batch(row.id(), row.projectId(), row.environment(), row.service(), row.artifactId(),
                row.migrationPhase(), row.configVersionId(), row.delivery(), row.status(), row.haltReason(),
                row.requestedBy(), row.createdAt(), row.finishedAt(), targets(row.id()));
    }

    private List<Target> targets(String batchId) {
        return jdbc.query("""
                SELECT t.server_id, t.position, t.status, t.release_id, r.status AS release_status,
                       r.generation AS release_generation, t.started_at, t.finished_at
                FROM project_release_batch_targets t
                LEFT JOIN project_releases r ON r.id=t.release_id
                WHERE t.batch_id=? ORDER BY t.position
                """, (rs, row) -> new Target(rs.getLong("server_id"), rs.getInt("position"), rs.getString("status"),
                rs.getString("release_id"), rs.getString("release_status"),
                rs.getObject("release_generation", Long.class),
                rs.getObject("started_at", LocalDateTime.class),
                rs.getObject("finished_at", LocalDateTime.class)), batchId);
    }

    private List<TargetRow> targetRows(String batchId) {
        return jdbc.query("""
                SELECT server_id, position, status, release_id
                FROM project_release_batch_targets WHERE batch_id=? ORDER BY position
                """, (rs, row) -> new TargetRow(rs.getLong("server_id"), rs.getInt("position"),
                rs.getString("status"), rs.getString("release_id")), batchId);
    }

    private List<Long> targetServerIds(String batchId) {
        return jdbc.queryForList("""
                SELECT server_id FROM project_release_batch_targets WHERE batch_id=? ORDER BY position
                """, Long.class, batchId);
    }

    private String releaseStatus(long project, String env, String releaseId, boolean lock) {
        if (releaseId == null) return null;
        return jdbc.query("SELECT status FROM project_releases WHERE id=? AND project_id=? AND environment=?"
                        + (lock ? " FOR UPDATE" : ""), (rs, row) -> rs.getString(1), releaseId, project, env)
                .stream().findFirst().orElse(null);
    }

    private void markTarget(String batchId, long serverId, String status, LocalDateTime finishedAt) {
        jdbc.update("""
                UPDATE project_release_batch_targets SET status=?, finished_at=?
                WHERE batch_id=? AND server_id=?
                """, status, finishedAt, batchId, serverId);
    }

    private Row findRequest(long project, long user, String requestId) {
        return jdbc.query(SEARCH + " WHERE project_id=? AND requested_by=? AND request_id=?",
                (rs, row) -> mapRow(rs), project, user, requestId).stream().findFirst().orElse(null);
    }

    private boolean assigned(long project, String env, long server) {
        return count("""
                SELECT COUNT(*) FROM project_nodes n JOIN servers s ON s.id=n.server_id AND s.deleted=0
                WHERE n.project_id=? AND n.environment=? AND n.server_id=?
                """, project, env, server) > 0;
    }

    private void requireRelease(long project, String env) {
        requireEnvironment(env);
        access.requireOwner(project);
        if ("prod".equals(env)) access.requireAdmin();
    }

    /** 恢复模式阻止新的批次创建与推进派发；取消批次仍需可用，便于管理员在解除恢复前清理活动批次。 */
    private void requireNotRecovering() {
        if (properties.getEngineering().isRecovery()) throw conflict();
    }

    private static void validateCreate(String env, Create request) {
        requireEnvironment(env);
        if (request == null || request.requestId() == null || request.artifactId() == null
                || request.service() == null || !NAME.matcher(request.service()).matches()) {
            throw invalid();
        }
        var serverIds = request.serverIds();
        if (serverIds == null || serverIds.isEmpty() || serverIds.size() > 32) throw invalid();
        var seen = new HashSet<Long>();
        for (Long server : serverIds) {
            if (server == null || server <= 0 || !seen.add(server)) throw invalid();
        }
        migrationPhase(request.migration());
        deliveryOf(request.delivery());
    }

    private static void requireEnvironment(String env) {
        if (env == null || !ENVIRONMENTS.contains(env)) throw invalid();
    }

    private static String migrationPhase(String raw) {
        if (raw == null || raw.isBlank()) return "none";
        if (!MIGRATIONS.contains(raw)) throw invalid();
        return raw;
    }

    private static String deliveryOf(String raw) {
        if (raw == null || raw.isBlank()) return "http";
        if (!DELIVERIES.contains(raw)) throw invalid();
        return raw;
    }

    private int count(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Integer.class, args));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static BusinessException conflict() {
        return new BusinessException(ErrorCode.RESOURCE_CONFLICT);
    }

    private static BusinessException missing() {
        return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }

    private record Row(String id, long projectId, String environment, String service, String artifactId,
            String migrationPhase, String configVersionId, String delivery, String status, String haltReason,
            long requestedBy, LocalDateTime createdAt, LocalDateTime finishedAt) { }

    private record TargetRow(long serverId, int position, String status, String releaseId) { }
}
