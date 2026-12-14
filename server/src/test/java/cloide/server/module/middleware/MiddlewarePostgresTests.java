package cloide.server.module.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

class MiddlewarePostgresTests {
    private static final long PROJECT = 50L, NODE = 13L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MiddlewareService middleware;
    private TransactionTemplate tx;
    private long instanceId;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT);
                """);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V38__project_members_environments_and_nodes.sql"),
                new ClassPathResource("db/migration/V48__node_job_capabilities.sql"),
                new ClassPathResource("db/migration/V49__project_alert_maintenance.sql"),
                new ClassPathResource("db/migration/V57__middleware_operations.sql"),
                new ClassPathResource("db/migration/V66__middleware_operation_alert.sql"),
                new ClassPathResource("db/migration/V77__middleware_upgrade_checks.sql"),
                new ClassPathResource("db/migration/V87__server_drains.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(4,'user','approved'),(5,'user','approved')");
        jdbc.update("INSERT INTO servers VALUES (13,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders'),(51,'other')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer'),(51,4,'developer'),(50,5,'viewer')");
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'dev')");
        putCapabilities("middleware.ops.v1");
        var access = new ProjectAccess(jdbc);
        var store = new MiddlewareStore(jdbc, json);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        middleware = new MiddlewareService(store, access, new NodeCapabilities(jdbc, json, access), json, clock, tx,
                new DefaultListableBeanFactory().getBeanProvider(MiddlewareChannel.class));
        login(2);
        instanceId = middleware.register(PROJECT, "orders-pg", NODE, "postgres", "/srv/cloide/orders-pg",
                "/mnt/backup/pg-wal").id();
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void backupSuccessReturnsGeneratedOutcomeAndReplaysTheSameRequest() {
        UUID request = UUID.randomUUID();
        var created = middleware.create(PROJECT, request, instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-001", null, null, null, null);
        assertEquals("queued", created.status());
        assertNull(created.outcome());
        var dispatch = tx.execute(s -> middleware.next(NODE)).orElseThrow();
        assertEquals("middleware.execute", dispatch.type());
        assertEquals("/srv/cloide/orders-pg", dispatch.payload().get("instance_path"));
        assertEquals("/mnt/backup/orders-pg-001", dispatch.payload().get("archive_path"));
        assertEquals("backup", dispatch.payload().get("action"));
        tx.executeWithoutResult(s -> middleware.accepted(NODE, created.operationId()));
        ObjectNode evidence = json.createObjectNode().put("sha256", "a".repeat(64)).put("bytes", 2048);
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));
        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("succeeded", done.status());
        assertEquals("backup_created", done.outcome());
        assertEquals("备份已生成", done.outcomeMessage());
        assertEquals(2048, done.evidence().path("bytes").asInt());
        var replay = middleware.create(PROJECT, request, instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-001", null, null, null, null);
        assertEquals(created.operationId(), replay.operationId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_middleware_operations", Integer.class));
    }

    @Test void drainingNodeCancelsAQueuedOperationAndStillDispatchesAnAcceptedOne() {
        var waiting = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-002", null, null, null, null);
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (?,?,CURRENT_TIMESTAMP(6))",
                NODE, 5L);
        assertTrue(tx.execute(s -> middleware.next(NODE)).isEmpty());
        assertEquals("cancelled", middleware.read(PROJECT, waiting.operationId()).status());
        assertEquals("node_draining", middleware.read(PROJECT, waiting.operationId()).lastError());
        jdbc.update("DELETE FROM server_drains WHERE server_id=?", NODE);
        var started = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-003", null, null, null, null);
        tx.executeWithoutResult(s -> middleware.next(NODE));
        tx.executeWithoutResult(s -> middleware.accepted(NODE, started.operationId()));
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (?,?,CURRENT_TIMESTAMP(6))",
                NODE, 5L);
        var dispatch = tx.execute(s -> middleware.next(NODE)).orElseThrow();
        assertEquals("middleware.execute", dispatch.type());
        assertEquals(started.operationId(), dispatch.payload().get("operation_id"));
    }

    @Test
    void lostReceiptDoesNotRunRestoreTwice() {
        UUID request = UUID.randomUUID();
        var created = middleware.create(PROJECT, request, instanceId, "restore", "pitr",
                "/mnt/backup/pg-wal", "/srv/cloide/orders-pg-verify", null, "base-1", "after_payment");
        tx.executeWithoutResult(s -> middleware.accepted(NODE, created.operationId()));
        ObjectNode evidence = pitrEvidence();
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "checked"));
        // 丢失确认后节点重放同一回执，账本保持一次成功。
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "checked"));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "failed", null, "nope")))
                .getErrorCode());
        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("succeeded", done.status());
        assertEquals("restored_verified", done.outcome());
        assertEquals("已恢复并核验", done.outcomeMessage());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_middleware_operations WHERE status='succeeded'", Integer.class));
    }

    @Test
    void pitrRestoreKeepsOrdersBeforePointAndRejectsIncompleteEvidence() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "restore", "pitr",
                "/mnt/backup/pg-wal", "/srv/cloide/orders-pg-verify", null, "base-1", "after_payment");
        ObjectNode incomplete = json.createObjectNode().put("sourceWritable", true);
        incomplete.putArray("sourceOrders").add(301).add(302);
        incomplete.putArray("restoredOrders").add(301).add(302);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", incomplete, "bad")))
                .getErrorCode());
        assertEquals("queued", middleware.read(PROJECT, created.operationId()).status());
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", pitrEvidence(), "ok"));
        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("已恢复并核验", done.outcomeMessage());
        assertEquals(301, done.evidence().path("restoredOrders").get(0).asInt());
        assertEquals(302, done.evidence().path("excludedOrders").get(0).asInt());
        assertTrue(done.evidence().path("sourceWritable").asBoolean());
    }

    @Test
    void otherProjectAndNodesWithoutCapabilityAreRejected() {
        login(5);
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                        "/mnt/backup/x", null, null, null, null)).getErrorCode());
        login(2);
        putCapabilities();
        assertEquals(ErrorCode.MIDDLEWARE_CAPABILITY_MISSING, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                        "/mnt/backup/x", null, null, null, null)).getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_middleware_operations", Integer.class));
    }

    private ObjectNode pitrEvidence() {
        ObjectNode evidence = json.createObjectNode().put("sourceWritable", true)
                .put("pointName", "after_payment").put("replayedLsn", "0/40071E0");
        evidence.putArray("sourceOrders").add(301).add(302);
        evidence.putArray("restoredOrders").add(301);
        evidence.putArray("excludedOrders").add(302);
        return evidence;
    }

    @Test
    void queuedOperationIsCancelledWhenTheRequesterLosesRunPermission() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-002", null, null, null, null);
        jdbc.update("INSERT INTO users VALUES (6,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES (50,6,'developer')");
        login(6);
        var other = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-003", null, null, null, null);
        jdbc.update("UPDATE project_members SET member_role='viewer' WHERE project_id=50 AND user_id=2");
        var dispatch = tx.execute(s -> middleware.next(NODE)).orElseThrow();
        assertEquals(other.operationId(), dispatch.payload().get("operation_id"));
        var row = middleware.read(PROJECT, created.operationId());
        assertEquals("cancelled", row.status());
        assertEquals("actor_revoked", row.lastError());
        assertNull(row.outcome());
    }

    @Test
    void restoreCitesTheAlertOnTheSameNodeAndRejectsAMismatch() {
        jdbc.update("""
                INSERT INTO project_alert_scopes
                  (alert_id,project_id,server_id,environment,metric,level,current_value,threshold_value,triggered_at)
                VALUES (9,50,13,'dev','cpu','warning',95,90,CURRENT_TIMESTAMP),
                       (10,50,99,'dev','cpu','warning',95,90,CURRENT_TIMESTAMP),
                       (11,51,13,'dev','cpu','warning',95,90,CURRENT_TIMESTAMP)
                """);
        UUID request = UUID.randomUUID();
        var created = middleware.create(PROJECT, request, instanceId, "restore", "logical",
                "/mnt/backup/orders-pg-001", "/srv/cloide/orders-pg-restored", null, null, null, 9L);
        assertEquals(9L, created.alertId());
        var replay = middleware.create(PROJECT, request, instanceId, "restore", "logical",
                "/mnt/backup/orders-pg-001", "/srv/cloide/orders-pg-restored", null, null, null, 9L);
        assertEquals(created.operationId(), replay.operationId());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, request, instanceId, "restore", "logical",
                        "/mnt/backup/orders-pg-001", "/srv/cloide/orders-pg-restored", null, null, null, null))
                .getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, UUID.randomUUID(), instanceId, "restore", "logical",
                        "/mnt/backup/orders-pg-001", "/srv/cloide/orders-pg-other", null, null, null, 11L))
                .getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, UUID.randomUUID(), instanceId, "restore", "logical",
                        "/mnt/backup/orders-pg-001", "/srv/cloide/orders-pg-wrong-node", null, null, null, 10L))
                .getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                        "/mnt/backup/orders-pg-001", null, null, null, null, 9L))
                .getErrorCode());
        assertNull(middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-002", null, null, null, null).alertId());
    }

    @Test
    void upgradeCheckNeedsTheSupportedImageAndARestoreOfThatArchive() {
        login(5);
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> middleware.recordUpgradeCheck(PROJECT, instanceId)).getErrorCode());
        login(2);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.recordUpgradeCheck(PROJECT, instanceId)).getErrorCode());
        succeed("backup", "/mnt/backup/orders-pg-plain", null, backupEvidence(null));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.recordUpgradeCheck(PROJECT, instanceId)).getErrorCode());
        String archive = "/mnt/backup/orders-pg-current";
        String backupId = succeed("backup", archive, null, backupEvidence("postgres:18.6-alpine3.23"));
        succeed("restore", "/mnt/backup/orders-pg-other", "/srv/cloide/orders-pg-other", logicalRestore());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.recordUpgradeCheck(PROJECT, instanceId)).getErrorCode());
        String restoreId = succeed("restore", archive, "/srv/cloide/orders-pg-verified", logicalRestore());
        var recorded = middleware.recordUpgradeCheck(PROJECT, instanceId);
        assertEquals(backupId, recorded.backupOperationId());
        assertEquals(restoreId, recorded.restoreOperationId());
        assertEquals("postgres:18.6-alpine3.23", recorded.productImage());
        assertEquals(recorded.id(), middleware.recordUpgradeCheck(PROJECT, instanceId).id());
        middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-open", null, null, null, null);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> middleware.recordUpgradeCheck(PROJECT, instanceId)).getErrorCode());
    }

    @Test
    void backupReceiptRejectsAnImageOutsideTheSupportedLine() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-old", null, null, null, null);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded",
                        backupEvidence("postgres:9.6"), "ok"))).getErrorCode());
        assertEquals("queued", middleware.read(PROJECT, created.operationId()).status());
    }

    @Test
    void upgradeCheckAcceptsThePinnedDigestForThatProduct() {
        String image = "postgres@sha256:" + "c".repeat(64);
        String archive = "/mnt/backup/orders-pg-pinned";
        succeed("backup", archive, null, backupEvidence(image));
        succeed("restore", archive, "/srv/cloide/orders-pg-pinned-restored", logicalRestore());
        assertEquals(image, middleware.recordUpgradeCheck(PROJECT, instanceId).productImage());
    }

    private ObjectNode backupEvidence(String image) {
        ObjectNode evidence = json.createObjectNode().put("sha256", "ab".repeat(32)).put("bytes", 2048);
        if (image != null) {
            evidence.put("productImage", image);
        }
        return evidence;
    }

    private ObjectNode logicalRestore() {
        ObjectNode evidence = json.createObjectNode().put("sourceWritable", true);
        evidence.putArray("sourceOrders").add(301);
        evidence.putArray("restoredOrders").add(301);
        return evidence;
    }

    private String succeed(String action, String archive, String target, ObjectNode evidence) {
        var created = middleware.create(PROJECT, UUID.randomUUID(), instanceId, action, "logical", archive, target,
                null, null, null);
        tx.executeWithoutResult(s -> middleware.next(NODE));
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));
        return created.operationId();
    }

    private void login(long id) {
        String role = id == 1 ? "admin" : "user";
        var principal = new AuthenticatedUser(id, "user-" + id, role, "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private void putCapabilities(String... actions) {
        var details = json.createObjectNode();
        details.put("os", "linux").put("arch", "amd64").put("cpus", 2);
        details.putArray("toolchains");
        details.putArray("repositories");
        var listed = details.putArray("actions");
        for (String action : actions) {
            listed.add(action);
        }
        jdbc.update("DELETE FROM node_job_capabilities WHERE server_id=?", NODE);
        jdbc.update("INSERT INTO node_job_capabilities(server_id,details_json) VALUES (?, ? FORMAT JSON)",
                NODE, details.toString());
    }
}
