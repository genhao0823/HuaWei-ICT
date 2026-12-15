package cloide.server.module.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class RollingUpgradeServiceTests {
    private static final long ADMIN = 1L;
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final ServerService servers = mock(ServerService.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private RollingUpgradeService upgrades;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V87__server_drains.sql"),
                new ClassPathResource("db/migration/V95__server_upgrade_rollouts.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT, agent_version VARCHAR(64));
                CREATE TABLE project_releases(server_id BIGINT, status VARCHAR(20));
                CREATE TABLE project_runs(server_id BIGINT, status VARCHAR(20));
                CREATE TABLE project_coding_tasks(server_id BIGINT, status VARCHAR(24));
                CREATE TABLE project_middleware_operations(server_id BIGINT, status VARCHAR(20));
                CREATE TABLE source_syncs(server_id BIGINT, status VARCHAR(20));
                CREATE TABLE project_connection_checks(app_server_id BIGINT, status VARCHAR(20));
                """);
        jdbc.update("INSERT INTO servers VALUES (11,0,NULL),(12,0,NULL),(13,0,NULL),(99,1,NULL)");
        for (long id : List.of(11L, 12L, 13L)) {
            when(servers.existsActive(id)).thenReturn(true);
        }
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        upgrades = new RollingUpgradeService(jdbc, access, new ServerDrainService(jdbc, servers, clock), clock);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void rolloutDrainsInOrderWaitsForInflightAndCompletes() {
        var rollout = commit(() -> upgrades.create(UUID.randomUUID(), List.of(11L, 12L, 13L), "v2.0.0"));
        assertEquals("active", rollout.status());
        assertEquals("v2.0.0", rollout.targetVersion());
        assertEquals(List.of("draining", "pending", "pending"),
                rollout.nodes().stream().map(RollingUpgradeService.Node::status).toList());
        assertTrue(ServerDrains.active(jdbc, 11));
        assertTrue(rollout.nodes().getFirst().inflight().clear());

        jdbc.update("INSERT INTO project_runs VALUES (11,'running')");
        var busy = assertThrows(BusinessException.class, () -> commit(() -> upgrades.advance(rolloutId(rollout.id()))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, busy.getErrorCode());
        var gate = assertInstanceOf(RollingUpgradeService.NodeBusy.class, busy.getData());
        assertEquals(1, gate.inflight().jobs());
        assertEquals("node_busy", gate.reason());

        jdbc.update("DELETE FROM project_runs");
        var mismatch = assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.advance(rolloutId(rollout.id()))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, mismatch.getErrorCode());
        var versionGate = assertInstanceOf(RollingUpgradeService.NodeVersion.class, mismatch.getData());
        assertEquals(11L, versionGate.serverId());
        assertEquals("v2.0.0", versionGate.expectedVersion());
        assertNull(versionGate.actualVersion());
        assertEquals("node_version_mismatch", versionGate.reason());
        assertTrue(ServerDrains.active(jdbc, 11));

        jdbc.update("UPDATE servers SET agent_version='v2.0.0' WHERE id IN (11,12,13)");
        var moved = commit(() -> upgrades.advance(rolloutId(rollout.id())));
        assertEquals(List.of("upgraded", "draining", "pending"),
                moved.nodes().stream().map(RollingUpgradeService.Node::status).toList());
        assertEquals("v2.0.0", moved.nodes().getFirst().agentVersion());
        assertFalse(ServerDrains.active(jdbc, 11));
        assertTrue(ServerDrains.active(jdbc, 12));
        assertNull(moved.nodes().getFirst().inflight());
        assertTrue(moved.nodes().get(1).inflight().clear());

        jdbc.update("INSERT INTO project_connection_checks VALUES (12,'accepted')");
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.advance(rolloutId(rollout.id())))).getErrorCode());
        jdbc.update("DELETE FROM project_connection_checks");

        commit(() -> upgrades.advance(rolloutId(rollout.id())));
        var finished = commit(() -> upgrades.advance(rolloutId(rollout.id())));
        assertEquals("completed", finished.status());
        assertEquals(List.of("upgraded", "upgraded", "upgraded"),
                finished.nodes().stream().map(RollingUpgradeService.Node::status).toList());
        assertFalse(ServerDrains.active(jdbc, 12));
        assertFalse(ServerDrains.active(jdbc, 13));
        assertTrue(finished.finishedAt() != null);
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> commit(() -> upgrades.advance(rolloutId(rollout.id()))))
                        .getErrorCode());
        verify(access, atLeastOnce()).requireAdmin();
    }

    @Test
    void replayIsIdempotentAndActiveRolloutBlocksSameNode() {
        var request = UUID.randomUUID();
        var first = commit(() -> upgrades.create(request, List.of(11L, 12L), null));
        assertEquals(first, commit(() -> upgrades.create(request, List.of(11L, 12L), null)));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(request, List.of(12L, 11L), null))).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(12L), null))).getErrorCode());
        // 不同节点的新批次仍可创建。
        var second = commit(() -> upgrades.create(UUID.randomUUID(), List.of(13L), null));
        assertTrue(ServerDrains.active(jdbc, 13));
        assertEquals("draining", second.nodes().getFirst().status());
    }

    @Test
    void cancelUndrainsCurrentAndLeavesUpgradedNodeDone() {
        var rollout = commit(() -> upgrades.create(UUID.randomUUID(), List.of(11L, 12L), null));
        commit(() -> upgrades.advance(rolloutId(rollout.id())));
        assertTrue(ServerDrains.active(jdbc, 12));
        var cancelled = commit(() -> upgrades.cancel(rolloutId(rollout.id())));
        assertEquals("cancelled", cancelled.status());
        assertEquals(List.of("upgraded", "cancelled"),
                cancelled.nodes().stream().map(RollingUpgradeService.Node::status).toList());
        assertFalse(ServerDrains.active(jdbc, 12));
        assertNull(cancelled.nodes().get(1).inflight());
        assertEquals(cancelled, commit(() -> upgrades.cancel(rolloutId(rollout.id()))));
        assertEquals(1, upgrades.list("cancelled").size());
        assertEquals(0, upgrades.list("active").size());
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> commit(() -> upgrades.advance(rolloutId(rollout.id()))))
                        .getErrorCode());
    }

    @Test
    void rolloutRejectsDrainingOrInvalidNodesAndListsRecentRollouts() {
        commit(() -> {
            new ServerDrainService(jdbc, servers, clock).start(13, ADMIN);
            return null;
        });
        var drained = assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(13L), null)));
        assertEquals("node_already_draining",
                assertInstanceOf(RollingUpgradeService.NodeState.class, drained.getData()).reason());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(11L, 11L), null))).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(99L), null))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(), null))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> commit(() -> upgrades.create(UUID.randomUUID(), List.of(11L), "bad version"))).getErrorCode());

        var one = commit(() -> upgrades.create(UUID.randomUUID(), List.of(11L), null));
        assertEquals(1, upgrades.list(null).size());
        assertEquals(1, upgrades.list("active").size());
        assertEquals(one.id(), upgrades.get(rolloutId(one.id())).id());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> upgrades.list("bogus")).getErrorCode());
    }

    private UUID rolloutId(String id) {
        return UUID.fromString(id);
    }

    private <T> T commit(Supplier<T> call) {
        return tx.execute(status -> call.get());
    }
}
