package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.middleware.MiddlewareChannel;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.server.service.ServerDrains;
import java.sql.ResultSet;
import java.sql.SQLException;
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

/**
 * 让中间件节点使用实例目录中的应用凭据验证 PostgreSQL/Redis/RabbitMQ 应用账号可以登录。
 * 地址拨测仍由发布节点通过连接检查独立完成；调用方不能提交凭据或认证结果。
 */
@Service
public class ConnectionAuthCheckService {
    public record Check(String checkId, long dependencyId, long middlewareServerId, long instanceId, String kind,
            String status, Boolean authenticated, String detail, LocalDateTime createdAt) {}
    public record Dispatch(String type, java.util.Map<String, Object> payload) {}

    private static final Duration DEADLINE = Duration.ofMinutes(5);
    private static final Duration GRACE = Duration.ofMinutes(5);
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;
    private final ObjectProvider<MiddlewareChannel> channel;

    public ConnectionAuthCheckService(JdbcTemplate jdbc, ProjectAccess access, Clock clock,
            ObjectProvider<MiddlewareChannel> channel) {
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
                SELECT check_id,dependency_id,middleware_server_id,instance_id,kind,status,authenticated,detail,created_at
                FROM project_connection_auth_checks WHERE project_id=? AND dependency_id=?
                ORDER BY id DESC LIMIT 20
                """, (rs, n) -> map(rs), project, dependency);
    }

    @Transactional
    public Check record(long project, long dependency, UUID requestId) {
        access.requireDeveloper(project);
        if (requestId == null || dependency < 1) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Edge edge = loadDependency(project, dependency).orElseThrow(
                () -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        long actor = access.principal().id();
        var existing = findByRequest(project, actor, requestId.toString());
        if (existing.isPresent()) {
            if (existing.get().dependencyId() != dependency) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return existing.get();
        }
        LocalDateTime created = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String checkId = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO project_connection_auth_checks
                      (check_id,project_id,dependency_id,request_id,actor_id,middleware_server_id,instance_id,kind,
                       status,deadline,created_at)
                    VALUES (?,?,?,?,?,?,?,?,'queued',?,?)
                    """, checkId, project, dependency, requestId.toString(), actor, edge.serverId(), edge.instanceId(),
                    edge.kind(), created.plus(DEADLINE), created);
        } catch (DuplicateKeyException raced) {
            var again = findByRequest(project, actor, requestId.toString());
            if (again.isPresent() && again.get().dependencyId() == dependency) {
                return again.get();
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        wake(edge.serverId());
        return find(project, checkId).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
    }

    @Transactional
    public Optional<Dispatch> next(long serverId) {
        var row = jdbc.query("""
                SELECT check_id,project_id,instance_id,kind,deadline,status
                FROM project_connection_auth_checks
                WHERE middleware_server_id=? AND status IN ('queued','accepted') ORDER BY id LIMIT 1 FOR UPDATE
                """, (rs, n) -> new Object[] {rs.getString("check_id"), rs.getLong("project_id"),
                        rs.getLong("instance_id"), rs.getString("kind"),
                        rs.getObject("deadline", LocalDateTime.class), rs.getString("status")}, serverId);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Object[] found = row.getFirst();
        if ("queued".equals(found[5]) && ServerDrains.active(jdbc, serverId)) {
            jdbc.update("""
                    UPDATE project_connection_auth_checks
                    SET status='cancelled', detail=?, finished_at=?
                    WHERE check_id=? AND status='queued'
                    """, ServerDrains.REASON, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), found[0]);
            return next(serverId);
        }
        var paths = jdbc.queryForList("""
                SELECT instance_path FROM project_middleware_instances WHERE id=? AND project_id=?
                """, String.class, found[2], found[1]);
        if (paths.isEmpty()) {
            jdbc.update("""
                    UPDATE project_connection_auth_checks
                    SET status='failed', authenticated=0, detail='instance_not_found', finished_at=?
                    WHERE check_id=? AND status IN ('queued','accepted')
                    """, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), found[0]);
            return next(serverId);
        }
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("check_id", found[0]);
        payload.put("project_id", found[1]);
        payload.put("kind", found[3]);
        payload.put("instance_path", paths.getFirst());
        payload.put("deadline", found[4] + "Z");
        return Optional.of(new Dispatch("middleware.auth_check", payload));
    }

    @Transactional
    public void accepted(long serverId, String checkId) {
        jdbc.update("""
                UPDATE project_connection_auth_checks
                SET status='accepted', accepted_at=COALESCE(accepted_at,?)
                WHERE check_id=? AND middleware_server_id=? AND status='queued'
                """, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), checkedId(checkId), serverId);
    }

    @Transactional
    public void finish(long serverId, String checkId, boolean authenticated, String detail) {
        String note = detail == null ? "" : detail.strip();
        if (note.length() > 64 || note.indexOf('\n') >= 0 || note.indexOf('\r') >= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (!authenticated && note.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (authenticated) {
            note = "";
        }
        var rows = jdbc.query("""
                SELECT status,authenticated,detail FROM project_connection_auth_checks
                WHERE check_id=? AND middleware_server_id=? FOR UPDATE
                """, (rs, n) -> new Object[] {rs.getString("status"), bool(rs, "authenticated"),
                        rs.getString("detail")}, checkedId(checkId), serverId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        Object[] found = rows.getFirst();
        String status = (String) found[0];
        Boolean prior = (Boolean) found[1];
        String priorDetail = (String) found[2];
        if ("succeeded".equals(status) || "failed".equals(status)) {
            boolean same = Boolean.valueOf(authenticated).equals(prior)
                    && (note.isEmpty() ? priorDetail == null : note.equals(priorDetail));
            if (!same) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                UPDATE project_connection_auth_checks
                SET status=?, authenticated=?, detail=?, finished_at=?
                WHERE check_id=? AND middleware_server_id=?
                """, authenticated ? "succeeded" : "failed", authenticated ? 1 : 0,
                note.isEmpty() ? null : note, now, checkedId(checkId), serverId);
        wake(serverId);
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    @Transactional
    public void expireStale() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                UPDATE project_connection_auth_checks
                SET status='uncertain', detail='deadline_exceeded', finished_at=?
                WHERE status IN ('queued','accepted') AND deadline < ?
                """, now, now.minus(GRACE));
    }

    private Optional<Edge> loadDependency(long project, long dependency) {
        return jdbc.query("""
                SELECT i.id AS instance_id,i.server_id,i.kind
                FROM project_service_dependencies d
                JOIN project_middleware_instances i ON i.id=d.instance_id AND i.project_id=d.project_id
                WHERE d.project_id=? AND d.id=?
                """, (rs, n) -> new Edge(rs.getLong("instance_id"), rs.getLong("server_id"), rs.getString("kind")),
                project, dependency).stream().findFirst();
    }

    private Optional<Check> findByRequest(long project, long actor, String requestId) {
        return jdbc.query("""
                SELECT check_id,dependency_id,middleware_server_id,instance_id,kind,status,authenticated,detail,created_at
                FROM project_connection_auth_checks WHERE project_id=? AND actor_id=? AND request_id=?
                """, (rs, n) -> map(rs), project, actor, requestId).stream().findFirst();
    }

    private Optional<Check> find(long project, String checkId) {
        return jdbc.query("""
                SELECT check_id,dependency_id,middleware_server_id,instance_id,kind,status,authenticated,detail,created_at
                FROM project_connection_auth_checks WHERE project_id=? AND check_id=?
                """, (rs, n) -> map(rs), project, checkId).stream().findFirst();
    }

    private static Check map(ResultSet rs) throws SQLException {
        return new Check(rs.getString("check_id"), rs.getLong("dependency_id"),
                rs.getLong("middleware_server_id"), rs.getLong("instance_id"), rs.getString("kind"),
                rs.getString("status"), bool(rs, "authenticated"), rs.getString("detail"),
                rs.getObject("created_at", LocalDateTime.class));
    }

    private static Boolean bool(ResultSet rs, String column) throws SQLException {
        Object raw = rs.getObject(column);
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

    public static String checkedId(String checkId) {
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
        MiddlewareChannel current = channel.getIfAvailable();
        if (current == null) {
            return;
        }
        try {
            current.wakeAuth(serverId);
        } catch (Exception ignored) {
            // 节点下一次 middleware.ready 仍会拉取还在排队的检查。
        }
    }

    private record Edge(long instanceId, long serverId, String kind) {}
}
