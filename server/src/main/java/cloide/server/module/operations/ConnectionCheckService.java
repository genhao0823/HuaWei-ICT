package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.middleware.ListenEndpoint;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.server.service.ServerDrains;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 让发布所在节点拨一次备份回执里冻结的监听地址。调用方不能提交地址或连通结果。 */
@Service
public class ConnectionCheckService {
    public record Check(String checkId, long dependencyId, long appServerId, String listenHost, int listenPort,
            String status, Boolean reachable, String detail, LocalDateTime createdAt) {}
    public record Dispatch(String type, java.util.Map<String, Object> payload) {}

    private static final Duration DEADLINE = Duration.ofMinutes(10);
    private static final Duration GRACE = Duration.ofMinutes(5);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;
    private final ObjectProvider<LinkChannel> channel;

    public ConnectionCheckService(JdbcTemplate jdbc, ProjectAccess access, Clock clock,
            ObjectProvider<LinkChannel> channel) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
        this.channel = channel;
    }

    public List<Check> list(long project, long dependency) {
        access.requireRead(project);
        if (dependency < 1 || loadDependency(project, dependency).isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return jdbc.query("""
                SELECT check_id,dependency_id,app_server_id,listen_host,listen_port,status,reachable,detail,created_at
                FROM project_connection_checks WHERE project_id=? AND dependency_id=?
                ORDER BY id DESC LIMIT 20
                """, (rs, row) -> map(rs), project, dependency);
    }

    @Transactional
    public Check record(long project, long dependency, UUID requestId) {
        access.requireDeveloper(project);
        if (requestId == null || dependency < 1) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var edge = loadDependency(project, dependency).orElseThrow(
                () -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        long actor = access.principal().id();
        var existing = findByRequest(project, actor, requestId.toString());
        if (existing.isPresent()) {
            return existing.get();
        }
        long appServer = appServer(project, edge.environment(), edge.service());
        ListenEndpoint.Endpoint listen = listen(project, edge.instanceId());
        LocalDateTime created = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String checkId = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO project_connection_checks
                      (check_id,project_id,dependency_id,request_id,actor_id,app_server_id,listen_host,listen_port,
                       status,deadline,created_at)
                    VALUES (?,?,?,?,?,?,?,?,'queued',?,?)
                    """, checkId, project, dependency, requestId.toString(), actor, appServer, listen.host(),
                    listen.port(), created.plus(DEADLINE), created);
        } catch (DuplicateKeyException raced) {
            return findByRequest(project, actor, requestId.toString())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
        }
        wake(appServer);
        return find(project, checkId).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
    }

    @Transactional
    public Optional<Dispatch> next(long serverId) {
        var row = jdbc.query("""
                SELECT check_id,listen_host,listen_port,deadline,status FROM project_connection_checks
                WHERE app_server_id=? AND status IN ('queued','accepted') ORDER BY id LIMIT 1 FOR UPDATE
                """, (rs, n) -> new Object[] {rs.getString("check_id"), rs.getString("listen_host"),
                        rs.getInt("listen_port"), rs.getObject("deadline", LocalDateTime.class),
                        rs.getString("status")}, serverId);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Object[] found = row.getFirst();
        if ("queued".equals(found[4]) && ServerDrains.active(jdbc, serverId)) {
            jdbc.update("""
                    UPDATE project_connection_checks
                    SET status='cancelled', detail=?, finished_at=?
                    WHERE check_id=? AND status='queued'
                    """, ServerDrains.REASON, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), found[0]);
            return next(serverId);
        }
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("check_id", found[0]);
        payload.put("host", found[1]);
        payload.put("port", found[2]);
        payload.put("deadline", found[3] + "Z");
        return Optional.of(new Dispatch("link.check", payload));
    }

    @Transactional
    public void accepted(long serverId, String checkId) {
        jdbc.update("""
                UPDATE project_connection_checks SET status='accepted'
                WHERE check_id=? AND app_server_id=? AND status='queued'
                """, checked(checkId), serverId);
    }

    @Transactional
    public void finish(long serverId, String checkId, boolean reachable, String detail) {
        String note = detail == null ? "" : detail.strip();
        if (note.length() > 64 || note.indexOf('\n') >= 0 || note.indexOf('\r') >= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (!reachable && note.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (reachable) {
            note = "";
        }
        var rows = jdbc.query("""
                SELECT status,reachable,detail FROM project_connection_checks
                WHERE check_id=? AND app_server_id=? FOR UPDATE
                """, (rs, n) -> new Object[] {rs.getString("status"), reach(rs), rs.getString("detail")},
                checked(checkId), serverId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        String status = (String) rows.getFirst()[0];
        Boolean prior = (Boolean) rows.getFirst()[1];
        String priorDetail = (String) rows.getFirst()[2];
        if ("succeeded".equals(status) || "failed".equals(status)) {
            boolean same = Boolean.valueOf(reachable).equals(prior)
                    && (note.isEmpty() ? priorDetail == null : note.equals(priorDetail));
            if (!same) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                UPDATE project_connection_checks
                SET status=?, reachable=?, detail=?, finished_at=?
                WHERE check_id=? AND app_server_id=?
                """, reachable ? "succeeded" : "failed", reachable ? 1 : 0, note.isEmpty() ? null : note, now,
                checked(checkId), serverId);
        wake(serverId);
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    @Transactional
    public void expireStale() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                UPDATE project_connection_checks
                SET status='uncertain', detail='deadline_exceeded', finished_at=?
                WHERE status IN ('queued','accepted') AND deadline < ?
                """, now, now.minus(GRACE));
    }

    /**
     * 先拨这个服务最近一次站点发布所在的节点。后健康的消费者不能把拨测从仍在跑站点的机器上拿走。
     * 只有消费者发布时才拨消费者那台。同一条链接里仍是代次最大的那次，不要求已经健康。
     */
    private long appServer(long project, String environment, String service) {
        var servers = jdbc.query("""
                SELECT r.server_id FROM project_releases r
                JOIN project_nodes n ON n.server_id=r.server_id AND n.project_id=r.project_id
                  AND n.environment=r.environment
                JOIN servers s ON s.id=r.server_id AND s.deleted=0
                WHERE r.project_id=? AND r.environment=? AND r.service=?
                ORDER BY CASE WHEN r.delivery='consumer' THEN 1 ELSE 0 END, r.generation DESC LIMIT 1
                """, (rs, n) -> rs.getLong(1), project, environment, service);
        if (servers.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return servers.getFirst();
    }

    private ListenEndpoint.Endpoint listen(long project, long instanceId) {
        var evidence = jdbc.query("""
                SELECT evidence_json FROM project_middleware_operations
                WHERE project_id=? AND instance_id=? AND action='backup' AND status='succeeded'
                ORDER BY id DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), project, instanceId);
        if (evidence.isEmpty() || evidence.getFirst() == null) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        try {
            JsonNode node = JSON.readTree(evidence.getFirst());
            return ListenEndpoint.read(node).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
        } catch (BusinessException failed) {
            throw failed;
        } catch (Exception invalid) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    private Optional<Dependency> loadDependency(long project, long dependency) {
        return jdbc.query("""
                SELECT id,environment,service,instance_id FROM project_service_dependencies
                WHERE project_id=? AND id=?
                """, (rs, n) -> new Dependency(rs.getString("environment"), rs.getString("service"),
                        rs.getLong("instance_id")), project, dependency).stream().findFirst();
    }

    private Optional<Check> findByRequest(long project, long actor, String requestId) {
        return jdbc.query("""
                SELECT check_id,dependency_id,app_server_id,listen_host,listen_port,status,reachable,detail,created_at
                FROM project_connection_checks WHERE project_id=? AND actor_id=? AND request_id=?
                """, (rs, n) -> map(rs), project, actor, requestId).stream().findFirst();
    }

    private Optional<Check> find(long project, String checkId) {
        return jdbc.query("""
                SELECT check_id,dependency_id,app_server_id,listen_host,listen_port,status,reachable,detail,created_at
                FROM project_connection_checks WHERE project_id=? AND check_id=?
                """, (rs, n) -> map(rs), project, checkId).stream().findFirst();
    }

    private static Check map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Check(rs.getString("check_id"), rs.getLong("dependency_id"), rs.getLong("app_server_id"),
                rs.getString("listen_host"), rs.getInt("listen_port"), rs.getString("status"), reach(rs),
                rs.getString("detail"), rs.getObject("created_at", LocalDateTime.class));
    }

    private static Boolean reach(java.sql.ResultSet rs) throws java.sql.SQLException {
        Object raw = rs.getObject("reachable");
        if (raw == null || rs.wasNull()) {
            return null;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof Number number) {
            return number.intValue() != 0;
        }
        return null;
    }

    private static String checked(String checkId) {
        try {
            if (!UUID.fromString(checkId).toString().equals(checkId)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return checkId;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    private void wake(long serverId) {
        LinkChannel current = channel.getIfAvailable();
        if (current == null) {
            return;
        }
        try {
            current.wake(serverId);
        } catch (Exception ignored) {
            // 节点下一次 link.ready 仍会拉取还在排队的检查。
        }
    }

    private record Dependency(String environment, String service, long instanceId) {}
}
