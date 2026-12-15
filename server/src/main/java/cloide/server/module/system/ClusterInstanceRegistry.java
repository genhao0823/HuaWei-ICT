package cloide.server.module.system;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 登记当前中控实例并维护心跳；供管理员在多实例故障核对时查看。 */
@Service
public class ClusterInstanceRegistry {
    public record Instance(String instanceId, String startedAt, String heartbeatAt, String stoppedAt,
            boolean live, long ownedNodes, long activeLeases, long workspaceRoutes) {
        public Instance(String instanceId, String startedAt, String heartbeatAt, String stoppedAt,
                boolean live, long ownedNodes, long activeLeases) {
            this(instanceId, startedAt, heartbeatAt, stoppedAt, live, ownedNodes, activeLeases, 0);
        }
    }

    public record Eviction(String eventId, String instanceId, long actorId, long removedOwners,
            long removedLeases, long removedWorkspaceRoutes, String createdAt) {
        public Eviction(String eventId, String instanceId, long actorId, long removedOwners,
                long removedLeases, String createdAt) {
            this(eventId, instanceId, actorId, removedOwners, removedLeases, 0, createdAt);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(ClusterInstanceRegistry.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private static final long LIVE_SECONDS = 45;

    private final ClusterInstanceIdentity identity;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ProjectAccess access;

    public ClusterInstanceRegistry(ClusterInstanceIdentity identity, JdbcTemplate jdbc, Clock clock,
            ProjectAccess access) {
        this.identity = identity;
        this.jdbc = jdbc;
        this.clock = clock;
        this.access = access;
    }

    @PostConstruct
    public void registerOnStart() {
        try {
            register();
        } catch (DataAccessException unavailable) {
            LOG.warn("cluster instance register failed for {}: {}", identity.id(), unavailable.toString());
        }
    }

    @PreDestroy
    public void stopOnShutdown() {
        try {
            stop();
        } catch (DataAccessException unavailable) {
            LOG.warn("cluster instance stop mark failed for {}: {}", identity.id(), unavailable.toString());
        }
    }

    public void register() {
        LocalDateTime now = now();
        jdbc.update("""
                INSERT INTO cluster_instances(instance_id,started_at,heartbeat_at) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE heartbeat_at=?, stopped_at=NULL
                """, identity.id(), now, now, now);
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 10_000)
    public void heartbeat() {
        try {
            jdbc.update("UPDATE cluster_instances SET heartbeat_at=? WHERE instance_id=? AND stopped_at IS NULL",
                    now(), identity.id());
        } catch (DataAccessException unavailable) {
            LOG.warn("cluster instance heartbeat failed for {}: {}", identity.id(), unavailable.toString());
        }
    }

    public void stop() {
        LocalDateTime now = now();
        jdbc.update("UPDATE cluster_instances SET stopped_at=? WHERE instance_id=? AND stopped_at IS NULL",
                now, identity.id());
    }

    public List<Instance> instances() {
        access.requireAdmin();
        LocalDateTime now = now();
        LocalDateTime cutoff = now.minusSeconds(LIVE_SECONDS);
        return jdbc.query("""
                SELECT i.instance_id, i.started_at, i.heartbeat_at, i.stopped_at,
                       (SELECT COUNT(*) FROM node_connection_owners c WHERE c.instance_id = i.instance_id) AS owned_nodes,
                       (SELECT COUNT(*) FROM node_dispatch_leases l
                         WHERE l.holder = i.instance_id AND l.leased_until > ?) AS active_leases,
                       (SELECT COUNT(*) FROM workspace_routes r WHERE r.instance_id = i.instance_id) AS workspace_routes
                FROM cluster_instances i
                ORDER BY i.heartbeat_at DESC, i.instance_id
                LIMIT 100
                """, (rs, row) -> {
            LocalDateTime started = rs.getObject("started_at", LocalDateTime.class);
            LocalDateTime heartbeat = rs.getObject("heartbeat_at", LocalDateTime.class);
            LocalDateTime stopped = rs.getObject("stopped_at", LocalDateTime.class);
            return new Instance(rs.getString("instance_id"), time(started), time(heartbeat), time(stopped),
                    stopped == null && heartbeat != null && !heartbeat.isBefore(cutoff),
                    rs.getLong("owned_nodes"), rs.getLong("active_leases"), rs.getLong("workspace_routes"));
        }, now);
    }

    /**
     * 清理已停止或心跳过期的失效实例遗留的连接归属与派发租约。
     * 只允许清理非当前实例且不在新鲜窗口内者；清理动作按管理员与 requestId 幂等并写入审计。
     */
    @Transactional
    public Eviction evict(String instanceId, UUID requestId) {
        access.requireAdmin();
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String id = checkedInstanceId(instanceId);
        long actor = access.principal().id();
        var existing = findEviction(actor, requestId.toString());
        if (existing.isPresent()) {
            if (!existing.get().instanceId().equals(id)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return existing.get();
        }
        if (id.equals(identity.id())) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        var rows = jdbc.query("""
                SELECT stopped_at, heartbeat_at FROM cluster_instances WHERE instance_id=? FOR UPDATE
                """, (rs, row) -> new Object[] {rs.getObject("stopped_at", LocalDateTime.class),
                rs.getObject("heartbeat_at", LocalDateTime.class)}, id);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        LocalDateTime now = now();
        LocalDateTime cutoff = now.minusSeconds(LIVE_SECONDS);
        LocalDateTime stopped = (LocalDateTime) rows.getFirst()[0];
        LocalDateTime heartbeat = (LocalDateTime) rows.getFirst()[1];
        boolean live = stopped == null && heartbeat != null && !heartbeat.isBefore(cutoff);
        if (live) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        int removedOwners = jdbc.update("DELETE FROM node_connection_owners WHERE instance_id=?", id);
        int removedLeases = jdbc.update("DELETE FROM node_dispatch_leases WHERE holder=?", id);
        int removedWorkspaceRoutes = jdbc.update("DELETE FROM workspace_routes WHERE instance_id=?", id);
        jdbc.update("UPDATE cluster_instances SET stopped_at=COALESCE(stopped_at,?) WHERE instance_id=?", now, id);
        String eventId = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO cluster_instance_evictions
                      (event_id,instance_id,actor_id,request_id,removed_owners,removed_leases,
                       removed_workspace_routes,created_at)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, eventId, id, actor, requestId.toString(), removedOwners, removedLeases,
                    removedWorkspaceRoutes, now);
        } catch (DuplicateKeyException raced) {
            var again = findEviction(actor, requestId.toString());
            if (again.isPresent() && again.get().instanceId().equals(id)) return again.get();
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return new Eviction(eventId, id, actor, removedOwners, removedLeases, removedWorkspaceRoutes, time(now));
    }

    public List<Eviction> evictions() {
        access.requireAdmin();
        return jdbc.query("""
                SELECT event_id,instance_id,actor_id,removed_owners,removed_leases,removed_workspace_routes,created_at
                FROM cluster_instance_evictions ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new Eviction(rs.getString("event_id"), rs.getString("instance_id"),
                rs.getLong("actor_id"), rs.getLong("removed_owners"), rs.getLong("removed_leases"),
                rs.getLong("removed_workspace_routes"),
                time(rs.getObject("created_at", LocalDateTime.class))));
    }

    private java.util.Optional<Eviction> findEviction(long actor, String requestId) {
        return jdbc.query("""
                SELECT event_id,instance_id,actor_id,removed_owners,removed_leases,removed_workspace_routes,created_at
                FROM cluster_instance_evictions WHERE actor_id=? AND request_id=?
                """, (rs, row) -> new Eviction(rs.getString("event_id"), rs.getString("instance_id"),
                rs.getLong("actor_id"), rs.getLong("removed_owners"), rs.getLong("removed_leases"),
                rs.getLong("removed_workspace_routes"),
                time(rs.getObject("created_at", LocalDateTime.class))), actor, requestId).stream().findFirst();
    }

    private static String checkedInstanceId(String instanceId) {
        try {
            if (instanceId == null || !UUID.fromString(instanceId).toString().equals(instanceId)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return instanceId;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String time(LocalDateTime value) {
        return value == null ? null : TIME.format(value.atOffset(ZoneOffset.UTC));
    }
}
