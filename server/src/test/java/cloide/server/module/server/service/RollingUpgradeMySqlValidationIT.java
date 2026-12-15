package cloide.server.module.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.server.mapper.ServerMapper;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V95 滚动升级批次表、顺序排空和撤销 SQL。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RollingUpgradeMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class RollingUpgradeMySqlValidationIT {
    private static final long ADMIN = 990109L, N1 = 990106L, N2 = 990107L;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ServerMapper serverMapper;
    private RollingUpgradeService upgrades;

    @BeforeEach
    void open() {
        cleanup();
        for (long id : List.of(N1, N2)) {
            jdbc.update("""
                    INSERT INTO servers(id,name,host,ssh_host,ssh_port,ssh_user,ssh_auth_type)
                    VALUES (?,?,?,?,22,'user','password')
                    """, id, "rollout-it-" + id, "host-" + id, "host-" + id);
        }
        var servers = mock(ServerService.class);
        for (long id : List.of(N1, N2)) when(servers.existsActive(id)).thenReturn(true);
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        var clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
        upgrades = new RollingUpgradeService(jdbc, access, new ServerDrainService(jdbc, servers, clock), clock);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM server_upgrade_rollout_nodes WHERE rollout_id IN (SELECT id FROM server_upgrade_rollouts WHERE requested_by=?)", ADMIN);
        jdbc.update("DELETE FROM server_upgrade_rollouts WHERE requested_by=?", ADMIN);
        jdbc.update("DELETE FROM server_drains WHERE server_id IN (?,?)", N1, N2);
        jdbc.update("DELETE FROM servers WHERE id IN (?,?)", N1, N2);
    }

    @Test
    void v95CreatesRolloutTablesOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '95' AND success = 1", Integer.class));
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'server_upgrade_rollout_nodes'
                ORDER BY ordinal_position
                """, String.class);
        assertEquals(List.of("rollout_id", "server_id", "position", "status", "started_at", "finished_at"), columns);
    }

    @Test
    void v99StoresAgentVersionOnServers() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '99' AND success = 1", Integer.class));
        assertEquals("varchar(64)", jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'servers' AND column_name = 'agent_version'
                """, String.class));
        assertEquals("YES", jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'servers' AND column_name = 'agent_version'
                """, String.class));
    }

    @Test
    void rolloutSequentiallyDrainsAdvancesAndCancelsOnMySql() {
        var request = UUID.randomUUID();
        var created = upgrades.create(request, List.of(N1, N2), "v2");
        assertEquals("active", created.status());
        assertEquals("draining", created.nodes().getFirst().status());
        assertEquals("pending", created.nodes().get(1).status());
        assertTrue(drainActive(N1));
        assertFalse(drainActive(N2));
        assertEquals(created, upgrades.create(request, List.of(N1, N2), "v2"));

        assertEquals(ErrorCode.RESOURCE_CONFLICT, org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class, () -> upgrades.advance(UUID.fromString(created.id()))).getErrorCode());
        assertEquals(1, serverMapper.updateAgentVersion(N1, "v2"));
        assertEquals(0, serverMapper.updateAgentVersion(N1, "v2"));
        assertEquals(1, serverMapper.updateAgentVersion(N2, "v2"));
        var moved = upgrades.advance(UUID.fromString(created.id()));
        assertEquals("upgraded", moved.nodes().getFirst().status());
        assertEquals("draining", moved.nodes().get(1).status());
        assertEquals("v2", moved.nodes().getFirst().agentVersion());
        assertFalse(drainActive(N1));
        assertTrue(drainActive(N2));

        var cancelled = upgrades.cancel(UUID.fromString(created.id()));
        assertEquals("cancelled", cancelled.status());
        assertEquals("cancelled", cancelled.nodes().get(1).status());
        assertFalse(drainActive(N2));
        assertEquals(1, upgrades.list("cancelled").size());
    }

    private boolean drainActive(long serverId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM server_drains WHERE server_id=?", Integer.class,
                serverId);
        return count != null && count > 0;
    }

    static final class TargetDatabaseGuard implements
            org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext> {
        @Override
        public void initialize(org.springframework.context.ConfigurableApplicationContext context) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
