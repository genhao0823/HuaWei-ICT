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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 登记当前中控实例并维护心跳；供管理员在多实例故障核对时查看。 */
@Service
public class ClusterInstanceRegistry {
    public record Instance(String instanceId, String startedAt, String heartbeatAt, String stoppedAt,
            boolean live, long ownedNodes, long activeLeases) {}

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
                         WHERE l.holder = i.instance_id AND l.leased_until > ?) AS active_leases
                FROM cluster_instances i
                ORDER BY i.heartbeat_at DESC, i.instance_id
                LIMIT 100
                """, (rs, row) -> {
            LocalDateTime started = rs.getObject("started_at", LocalDateTime.class);
            LocalDateTime heartbeat = rs.getObject("heartbeat_at", LocalDateTime.class);
            LocalDateTime stopped = rs.getObject("stopped_at", LocalDateTime.class);
            return new Instance(rs.getString("instance_id"), time(started), time(heartbeat), time(stopped),
                    stopped == null && heartbeat != null && !heartbeat.isBefore(cutoff),
                    rs.getLong("owned_nodes"), rs.getLong("active_leases"));
        }, now);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String time(LocalDateTime value) {
        return value == null ? null : TIME.format(value.atOffset(ZoneOffset.UTC));
    }
}
