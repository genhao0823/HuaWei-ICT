package cloide.server.module.server.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 节点滚动升级批次：按顺序逐台排空、确认没有在途工作、由管理员完成 Agent 升级后切到下一台。
 * 升级二进制或 Agent 重启本身仍在节点上执行；本服务负责排空顺序、在途工作和排空撤销。
 */
// Note: 节点滚动升级编排见 .agents/notes/implemented/architecture/2026-12-15-rolling-upgrade.md
@Service
public class RollingUpgradeService {
    public record Inflight(long releases, long jobs, long codingTasks, long middlewareOperations,
            long sourceSyncs, long connectionChecks) {
        public boolean clear() {
            return releases == 0 && jobs == 0 && codingTasks == 0 && middlewareOperations == 0
                    && sourceSyncs == 0 && connectionChecks == 0;
        }
    }
    public record Node(long serverId, int position, String status, LocalDateTime startedAt,
            LocalDateTime finishedAt, Inflight inflight, String agentVersion) { }
    public record Rollout(String id, long requestedBy, String targetVersion, String status,
            LocalDateTime createdAt, LocalDateTime finishedAt, List<Node> nodes) { }
    public record NodeState(long serverId, String reason) { }
    public record NodeBusy(long serverId, Inflight inflight, String reason) { }
    public record NodeVersion(long serverId, String expectedVersion, String actualVersion, String reason) { }

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ServerDrainService drains;
    private final Clock clock;

    public RollingUpgradeService(JdbcTemplate jdbc, ProjectAccess access, ServerDrainService drains, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.drains = drains;
        this.clock = clock;
    }

    @Transactional
    public Rollout create(UUID requestId, List<Long> serverIds, String targetVersion) {
        access.requireAdmin();
        if (requestId == null || serverIds == null || serverIds.isEmpty() || serverIds.size() > 32) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (targetVersion != null && (targetVersion.isBlank() || !targetVersion.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}"))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Set<Long> unique = new HashSet<>();
        for (Long server : serverIds) {
            if (server == null || server < 1 || !unique.add(server)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
        }
        for (long server : serverIds.stream().sorted().toList()) {
            if (jdbc.queryForList("SELECT id FROM servers WHERE id=? AND deleted=0 FOR UPDATE", Long.class, server).isEmpty()) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            }
        }
        long actor = access.principal().id();
        var replay = findRequest(actor, requestId.toString());
        if (replay != null) {
            List<Long> storedNodes = nodeIds(replay.id());
            if (!storedNodes.equals(serverIds) || !java.util.Objects.equals(replay.targetVersion(), targetVersion)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return view(replay);
        }
        for (long server : serverIds) {
            if (ServerDrains.active(jdbc, server)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                        new NodeState(server, "node_already_draining"));
            }
            Integer active = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM server_upgrade_rollout_nodes n
                    JOIN server_upgrade_rollouts r ON r.id=n.rollout_id
                    WHERE n.server_id=? AND r.status='active' AND n.status IN ('pending','draining')
                    """, Integer.class, server);
            if (active != null && active > 0) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                        new NodeState(server, "node_in_active_rollout"));
            }
        }
        String id = UUID.randomUUID().toString();
        LocalDateTime now = now();
        try {
            jdbc.update("""
                    INSERT INTO server_upgrade_rollouts
                      (id,request_id,requested_by,target_version,status,created_at)
                    VALUES (?,?,?,?,'active',?)
                    """, id, requestId.toString(), actor, targetVersion, now);
        } catch (DuplicateKeyException raced) {
            var again = findRequest(actor, requestId.toString());
            if (again == null) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            return view(again);
        }
        for (int i = 0; i < serverIds.size(); i++) {
            jdbc.update("""
                    INSERT INTO server_upgrade_rollout_nodes(rollout_id,server_id,position,status)
                    VALUES (?,?,?,'pending')
                    """, id, serverIds.get(i), i + 1);
        }
        long first = serverIds.getFirst();
        markNode(id, first, "draining", now, null);
        drains.start(first, actor);
        return view(read(id));
    }

    @Transactional
    public Rollout advance(UUID id) {
        access.requireAdmin();
        Row rollout = lock(id);
        if (!"active".equals(rollout.status())) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        long actor = access.principal().id();
        List<NodeRow> nodes = nodes(rollout.id());
        NodeRow current = nodes.stream().filter(n -> "draining".equals(n.status())).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
        Inflight inflight = inflight(current.serverId());
        if (!inflight.clear()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new NodeBusy(current.serverId(), inflight, "node_busy"));
        }
        if (rollout.targetVersion() != null && !rollout.targetVersion().equals(current.agentVersion())) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new NodeVersion(current.serverId(), rollout.targetVersion(), current.agentVersion(),
                            "node_version_mismatch"));
        }
        LocalDateTime now = now();
        markNode(rollout.id(), current.serverId(), "upgraded", current.startedAt(), now);
        drains.stop(current.serverId());
        NodeRow next = nodes.stream().filter(n -> "pending".equals(n.status()))
                .min(java.util.Comparator.comparingInt(NodeRow::position)).orElse(null);
        if (next == null) {
            jdbc.update("UPDATE server_upgrade_rollouts SET status='completed', finished_at=? WHERE id=?",
                    now, rollout.id());
        } else {
            if (ServerDrains.active(jdbc, next.serverId())) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                        new NodeState(next.serverId(), "node_already_draining"));
            }
            markNode(rollout.id(), next.serverId(), "draining", now, null);
            drains.start(next.serverId(), actor);
        }
        return view(read(rollout.id()));
    }

    @Transactional
    public Rollout cancel(UUID id) {
        access.requireAdmin();
        Row rollout = lock(id);
        if ("cancelled".equals(rollout.status())) return view(rollout);
        if (!"active".equals(rollout.status())) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        LocalDateTime now = now();
        List<NodeRow> nodes = nodes(rollout.id());
        for (NodeRow node : nodes) {
            if ("draining".equals(node.status())) {
                drains.stop(node.serverId());
                markNode(rollout.id(), node.serverId(), "cancelled", node.startedAt(), now);
            } else if ("pending".equals(node.status())) {
                markNode(rollout.id(), node.serverId(), "cancelled", null, now);
            }
        }
        jdbc.update("UPDATE server_upgrade_rollouts SET status='cancelled', finished_at=? WHERE id=?",
                now, rollout.id());
        return view(read(rollout.id()));
    }

    public Rollout get(UUID id) {
        access.requireAdmin();
        return view(read(id.toString()));
    }

    public List<Rollout> list(String status) {
        access.requireAdmin();
        if (status != null && !status.isBlank() && !Set.of("active", "completed", "cancelled").contains(status)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        List<Rollout> result = new ArrayList<>();
        var rows = status == null || status.isBlank()
                ? jdbc.query("""
                    SELECT id,request_id,requested_by,target_version,status,created_at,finished_at
                    FROM server_upgrade_rollouts ORDER BY created_at DESC,id DESC LIMIT 20
                    """, (rs, row) -> map(rs))
                : jdbc.query("""
                    SELECT id,request_id,requested_by,target_version,status,created_at,finished_at
                    FROM server_upgrade_rollouts WHERE status=? ORDER BY created_at DESC,id DESC LIMIT 20
                    """, (rs, row) -> map(rs), status);
        for (Row row : rows) result.add(view(row));
        return result;
    }

    private Row lock(UUID id) {
        if (id == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return jdbc.query("""
                SELECT id,request_id,requested_by,target_version,status,created_at,finished_at
                FROM server_upgrade_rollouts WHERE id=? FOR UPDATE
                """, (rs, row) -> map(rs), id.toString()).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private Row read(String id) {
        return jdbc.query("""
                SELECT id,request_id,requested_by,target_version,status,created_at,finished_at
                FROM server_upgrade_rollouts WHERE id=?
                """, (rs, row) -> map(rs), id).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private Row findRequest(long actor, String requestId) {
        return jdbc.query("""
                SELECT id,request_id,requested_by,target_version,status,created_at,finished_at
                FROM server_upgrade_rollouts WHERE requested_by=? AND request_id=?
                """, (rs, row) -> map(rs), actor, requestId).stream().findFirst().orElse(null);
    }

    private List<NodeRow> nodes(String rolloutId) {
        return jdbc.query("""
                SELECT n.server_id,n.position,n.status,n.started_at,n.finished_at,s.agent_version
                FROM server_upgrade_rollout_nodes n
                LEFT JOIN servers s ON s.id=n.server_id AND s.deleted=0
                WHERE n.rollout_id=? ORDER BY n.position
                """, (rs, row) -> new NodeRow(rs.getLong("server_id"), rs.getInt("position"),
                rs.getString("status"), rs.getObject("started_at", LocalDateTime.class),
                rs.getObject("finished_at", LocalDateTime.class), rs.getString("agent_version")), rolloutId);
    }

    private List<Long> nodeIds(String rolloutId) {
        return jdbc.queryForList("""
                SELECT server_id FROM server_upgrade_rollout_nodes WHERE rollout_id=? ORDER BY position
                """, Long.class, rolloutId);
    }

    private void markNode(String rolloutId, long serverId, String status, LocalDateTime startedAt,
            LocalDateTime finishedAt) {
        jdbc.update("""
                UPDATE server_upgrade_rollout_nodes SET status=?, started_at=?, finished_at=?
                WHERE rollout_id=? AND server_id=?
                """, status, startedAt, finishedAt, rolloutId, serverId);
    }

    private Rollout view(Row row) {
        List<Node> nodes = new ArrayList<>();
        for (NodeRow node : nodes(row.id())) {
            Inflight inflight = "draining".equals(node.status()) ? inflight(node.serverId()) : null;
            nodes.add(new Node(node.serverId(), node.position(), node.status(), node.startedAt(),
                    node.finishedAt(), inflight, node.agentVersion()));
        }
        return new Rollout(row.id(), row.requestedBy(), row.targetVersion(), row.status(), row.createdAt(),
                row.finishedAt(), List.copyOf(nodes));
    }

    private Inflight inflight(long serverId) {
        return new Inflight(
                count("SELECT COUNT(*) FROM project_releases WHERE server_id=? AND status IN ('applying','uncertain')",
                        serverId),
                count("SELECT COUNT(*) FROM project_runs WHERE server_id=? AND status IN ('dispatched','running','cancelling','uncertain')",
                        serverId),
                count("SELECT COUNT(*) FROM project_coding_tasks WHERE server_id=? AND status IN ('running','awaiting_approval','cancelling','uncertain')",
                        serverId),
                count("SELECT COUNT(*) FROM project_middleware_operations WHERE server_id=? AND status IN ('accepted','uncertain')",
                        serverId),
                count("SELECT COUNT(*) FROM source_syncs WHERE server_id=? AND status IN ('preparing','transferring','verifying','cancelling','uncertain')",
                        serverId),
                count("SELECT COUNT(*) FROM project_connection_checks WHERE app_server_id=? AND status IN ('accepted')",
                        serverId));
    }

    private long count(String sql, long serverId) {
        Long value = jdbc.queryForObject(sql, Long.class, serverId);
        return value == null ? 0 : value;
    }

    private Row map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getString("id"), rs.getString("request_id"), rs.getLong("requested_by"),
                rs.getString("target_version"), rs.getString("status"),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("finished_at", LocalDateTime.class));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record Row(String id, String requestId, long requestedBy, String targetVersion, String status,
            LocalDateTime createdAt, LocalDateTime finishedAt) { }
    private record NodeRow(long serverId, int position, String status, LocalDateTime startedAt,
            LocalDateTime finishedAt, String agentVersion) { }
}
