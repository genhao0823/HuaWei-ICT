package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.server.service.ServerDrains;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class MiddlewareStore {
    private static final String INSTANCE_FIELDS = """
            id,project_id,server_id,name,kind,instance_path,vault_path,created_by,created_at
            """;
    private static final String CHECK_FIELDS = """
            id,project_id,instance_id,actor_id,backup_operation_id,restore_operation_id,product_image,recorded_at
            """;
    private static final String OPERATION_FIELDS = """
            operation_id,request_id,project_id,server_id,instance_id,actor_id,action,kind,mode,archive_path,
            target_path,point_label,base_id,point_name,status,evidence_json,last_error,deadline,created_at,
            updated_at,accepted_at,finished_at,alert_id
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    MiddlewareStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    MiddlewareInstance insertInstance(long projectId, long serverId, String name, String kind, String instancePath,
            String vaultPath, long createdBy, LocalDateTime now) {
        try {
            jdbc.update("""
                    INSERT INTO project_middleware_instances
                      (project_id,server_id,name,kind,instance_path,vault_path,created_by,created_at)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, projectId, serverId, name, kind, instancePath, vaultPath, createdBy, now);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return jdbc.query("SELECT " + INSTANCE_FIELDS + " FROM project_middleware_instances WHERE project_id=? AND name=?",
                instanceRow(), projectId, name).getFirst();
    }

    List<MiddlewareInstance> listInstances(long projectId) {
        return jdbc.query("SELECT " + INSTANCE_FIELDS
                + " FROM project_middleware_instances WHERE project_id=? ORDER BY created_at DESC,id DESC LIMIT 50",
                instanceRow(), projectId);
    }

    MiddlewareInstance requireInstance(long projectId, long instanceId) {
        return jdbc.query("SELECT " + INSTANCE_FIELDS
                + " FROM project_middleware_instances WHERE project_id=? AND id=?", instanceRow(), projectId, instanceId)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    /** 告警必须已经冻结在本项目。空表示没有这行，不区分其他项目。 */
    Optional<Long> alertServer(long projectId, long alertId) {
        return jdbc.query("SELECT server_id FROM project_alert_scopes WHERE project_id=? AND alert_id=?",
                (rs, row) -> rs.getLong("server_id"), projectId, alertId).stream().findFirst();
    }

    void insertOperation(MiddlewareOperationRow row) {
        jdbc.update("""
                INSERT INTO project_middleware_operations
                  (operation_id,request_id,project_id,server_id,instance_id,actor_id,action,kind,mode,archive_path,
                   target_path,point_label,base_id,point_name,status,deadline,created_at,updated_at,alert_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.operationId, row.requestId, row.projectId, row.serverId, row.instanceId, row.actorId,
                row.action, row.kind, row.mode, row.archivePath, row.targetPath, row.pointLabel, row.baseId,
                row.pointName, row.status, row.deadline, row.createdAt, row.updatedAt, row.alertId);
    }

    Optional<MiddlewareOperation> findByRequest(long projectId, long actorId, String requestId) {
        return jdbc.query("SELECT " + OPERATION_FIELDS
                + " FROM project_middleware_operations WHERE project_id=? AND actor_id=? AND request_id=?",
                operationRow(), projectId, actorId, requestId).stream().findFirst();
    }

    MiddlewareOperation read(long projectId, String operationId) {
        return jdbc.query("SELECT " + OPERATION_FIELDS
                + " FROM project_middleware_operations WHERE project_id=? AND operation_id=?",
                operationRow(), projectId, operationId)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    List<MiddlewareOperation> listOperations(long projectId) {
        return jdbc.query("SELECT " + OPERATION_FIELDS
                + " FROM project_middleware_operations WHERE project_id=? ORDER BY created_at DESC,id DESC LIMIT 50",
                operationRow(), projectId);
    }

    MiddlewareOperation lockForNode(long serverId, String operationId) {
        return jdbc.query("SELECT " + OPERATION_FIELDS
                + " FROM project_middleware_operations WHERE server_id=? AND operation_id=? FOR UPDATE",
                operationRow(), serverId, operationId)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    boolean draining(long serverId) {
        return ServerDrains.active(jdbc, serverId);
    }

    Optional<MiddlewareOperation> lockNext(long serverId) {
        return jdbc.query("SELECT " + OPERATION_FIELDS
                + " FROM project_middleware_operations WHERE server_id=? AND status IN ('queued','accepted')"
                + " ORDER BY created_at,id LIMIT 1 FOR UPDATE", operationRow(), serverId).stream().findFirst();
    }

    void markAccepted(String operationId, LocalDateTime now) {
        jdbc.update("""
                UPDATE project_middleware_operations
                SET status='accepted', accepted_at=COALESCE(accepted_at,?), updated_at=?
                WHERE operation_id=? AND status IN ('queued','accepted')
                """, now, now, operationId);
    }

    void complete(String operationId, String status, String evidenceJson, String lastError, LocalDateTime now) {
        jdbc.update("""
                UPDATE project_middleware_operations
                SET status=?, evidence_json=?, last_error=?, finished_at=?, updated_at=?
                WHERE operation_id=?
                """, status, evidenceJson, lastError, now, now, operationId);
    }

    boolean hasOpenOperation(long instanceId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_middleware_operations
                WHERE instance_id=? AND status IN ('queued','accepted')
                """, Integer.class, instanceId);
        return count != null && count > 0;
    }

    Optional<MiddlewareOperation> latestSucceeded(long projectId, long instanceId, String action) {
        return jdbc.query("SELECT " + OPERATION_FIELDS + """
                 FROM project_middleware_operations
                WHERE project_id=? AND instance_id=? AND action=? AND status='succeeded'
                ORDER BY id DESC LIMIT 1
                """, operationRow(), projectId, instanceId, action).stream().findFirst();
    }

    Optional<MiddlewareOperation> latestSucceededRestore(long projectId, long instanceId, String archivePath) {
        return jdbc.query("SELECT " + OPERATION_FIELDS + """
                 FROM project_middleware_operations
                WHERE project_id=? AND instance_id=? AND action='restore' AND status='succeeded'
                  AND archive_path=?
                ORDER BY id DESC LIMIT 1
                """, operationRow(), projectId, instanceId, archivePath).stream().findFirst();
    }

    Optional<MiddlewareUpgradeCheck> findUpgradeCheck(long instanceId, String backupOperationId,
            String restoreOperationId) {
        return jdbc.query("SELECT " + CHECK_FIELDS + """
                 FROM middleware_upgrade_checks
                WHERE instance_id=? AND backup_operation_id=? AND restore_operation_id=?
                """, checkRow(), instanceId, backupOperationId, restoreOperationId).stream().findFirst();
    }

    MiddlewareUpgradeCheck insertUpgradeCheck(long projectId, long instanceId, long actorId, String backupOperationId,
            String restoreOperationId, String productImage, LocalDateTime recordedAt) {
        jdbc.update("""
                INSERT INTO middleware_upgrade_checks
                  (project_id,instance_id,actor_id,backup_operation_id,restore_operation_id,product_image,recorded_at)
                VALUES (?,?,?,?,?,?,?)
                """, projectId, instanceId, actorId, backupOperationId, restoreOperationId, productImage, recordedAt);
        return findUpgradeCheck(instanceId, backupOperationId, restoreOperationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
    }

    int expireStale(LocalDateTime cutoff, LocalDateTime now) {
        return jdbc.update("""
                UPDATE project_middleware_operations
                SET status='uncertain', last_error='deadline_exceeded', finished_at=?, updated_at=?
                WHERE status IN ('queued','accepted') AND deadline < ?
                """, now, now, cutoff);
    }

    private RowMapper<MiddlewareUpgradeCheck> checkRow() {
        return (rs, n) -> new MiddlewareUpgradeCheck(rs.getLong("id"), rs.getLong("project_id"),
                rs.getLong("instance_id"), rs.getLong("actor_id"), rs.getString("backup_operation_id"),
                rs.getString("restore_operation_id"), rs.getString("product_image"), stringify(rs, "recorded_at"));
    }

    private RowMapper<MiddlewareInstance> instanceRow() {
        return (rs, n) -> new MiddlewareInstance(rs.getLong("id"), rs.getLong("project_id"), rs.getLong("server_id"),
                rs.getString("name"), rs.getString("kind"), rs.getString("instance_path"), rs.getString("vault_path"),
                rs.getLong("created_by"), stringify(rs, "created_at"));
    }

    private RowMapper<MiddlewareOperation> operationRow() {
        return (rs, n) -> mapOperation(rs);
    }

    private MiddlewareOperation mapOperation(ResultSet rs) throws SQLException {
        String action = rs.getString("action");
        String status = rs.getString("status");
        return new MiddlewareOperation(rs.getString("operation_id"), rs.getString("request_id"),
                rs.getLong("project_id"), rs.getLong("server_id"), rs.getLong("instance_id"), rs.getLong("actor_id"),
                action, rs.getString("kind"), rs.getString("mode"), rs.getString("archive_path"),
                rs.getString("target_path"), rs.getString("point_label"), rs.getString("base_id"),
                rs.getString("point_name"), status, MiddlewareOperation.outcome(action, status),
                MiddlewareOperation.outcomeMessage(action, status), parse(rs.getString("evidence_json")),
                rs.getString("last_error"), stringify(rs, "created_at"), stringify(rs, "deadline"),
                stringify(rs, "updated_at"), stringify(rs, "accepted_at"), stringify(rs, "finished_at"),
                rs.getObject("alert_id", Long.class));
    }

    private com.fasterxml.jackson.databind.JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无效的中间件作业证据", e);
        }
    }

    private static String stringify(ResultSet rs, String column) throws SQLException {
        // 按字面量读（后端审计 #09）：DATETIME 一律是 UTC 字面量。
        // getTimestamp().toLocalDateTime() 会把字面量当成连接时区的时间，再按 JVM 默认时区还原，两者不一致时整体偏移。
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toString();
    }

    record MiddlewareOperationRow(String operationId, String requestId, long projectId, long serverId, long instanceId,
            long actorId, String action, String kind, String mode, String archivePath, String targetPath,
            String pointLabel, String baseId, String pointName, String status, LocalDateTime deadline,
            LocalDateTime createdAt, LocalDateTime updatedAt, Long alertId) {}
}
