package cloide.server.module.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.system.ClusterInstanceIdentity;
import cloide.server.module.system.ClusterInstanceRegistry;
import cloide.server.module.workspace.service.WorkspaceService;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "cloide.ai.enabled=false",
        "WORKSPACE_DOMAIN=ws-routing-it.example.test",
        "WORKSPACE_CONSOLE_ORIGIN=https://console.example.test",
        "WORKSPACE_GATEWAY_KEY=01234567890123456789012345678901"
})
@ContextConfiguration(initializers = WorkspaceClusterRoutingMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class WorkspaceClusterRoutingMySqlValidationIT {
    private static final long PROJECT = 910140001L;
    private static final long SERVER = 910140002L;
    private static final long ADMIN = 910140003L;
    private static final String DOMAIN = "ws-routing-it.example.test";
    private static final String CONSOLE = "https://console.example.test";
    private static final String KEY = "01234567890123456789012345678901";
    private static final String SLUG = "route-910140001";
    private static final String HOST = SLUG + "." + DOMAIN;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC);

    @Autowired
    private JdbcTemplate jdbc;

    private ProjectAccess access;
    private ClusterInstanceIdentity identityA;
    private ClusterInstanceIdentity identityB;
    private WorkspaceService serviceA;
    private WorkspaceService serviceB;
    private ClusterInstanceRegistry registryB;
    private String workspaceId;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO servers (id,name,host,ssh_host,ssh_user,ssh_auth_type,deleted)
                VALUES (?, 'ws-routing-it', ?, '127.0.0.1', 'cloide', 'password', 0)
                """, SERVER, "ws-routing-it-" + SERVER + ".local");
        identityA = new ClusterInstanceIdentity();
        identityB = new ClusterInstanceIdentity();
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ADMIN, "ws-routing-admin", "admin", "approved", null, null));
        when(access.canRun(anyLong(), anyLong(), anyLong())).thenReturn(true);
        SourceBaselineService baselines = mock(SourceBaselineService.class);
        serviceA = new WorkspaceService(jdbc, access, CLOCK, DOMAIN, CONSOLE, KEY, false, baselines,
                identityA);
        serviceB = new WorkspaceService(jdbc, access, CLOCK, DOMAIN, CONSOLE, KEY, false, baselines,
                identityB);
        registryB = new ClusterInstanceRegistry(identityB, jdbc, CLOCK, access);
    }

    @AfterEach
    void cleanup() {
        if (jdbc == null) {
            return;
        }
        jdbc.update("DELETE FROM workspace_routes WHERE project_id = ?", PROJECT);
        jdbc.update("""
                DELETE FROM workspace_credentials
                WHERE workspace_id IN (SELECT id FROM workspaces WHERE project_id = ?)
                """, PROJECT);
        jdbc.update("DELETE FROM workspaces WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM cluster_instance_evictions WHERE actor_id = ?", ADMIN);
        jdbc.update("DELETE FROM node_connection_owners WHERE server_id = ?", SERVER);
        jdbc.update("DELETE FROM node_dispatch_leases WHERE server_id = ?", SERVER);
        if (identityA != null) {
            jdbc.update("DELETE FROM cluster_instances WHERE instance_id = ?", identityA.id());
        }
        if (identityB != null) {
            jdbc.update("DELETE FROM cluster_instances WHERE instance_id = ?", identityB.id());
        }
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
    }

    @Test
    void v114CreatesRoutingTableColumnsCommentsAndIndexesOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '114' AND success = 1",
                Integer.class));
        assertEquals(8, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'workspace_routes'
                """, Integer.class));
        assertEquals("char(36)", columnType("workspace_routes", "workspace_id"));
        assertEquals("varchar(253)", columnType("workspace_routes", "hostname"));
        assertEquals("bigint unsigned", columnType("workspace_routes", "project_id"));
        assertEquals("bigint unsigned", columnType("workspace_routes", "server_id"));
        assertEquals("char(36)", columnType("workspace_routes", "instance_id"));
        assertEquals("bigint unsigned", columnType("workspace_routes", "revocation_epoch"));
        assertEquals("datetime(6)", columnType("workspace_routes", "routed_at"));
        assertEquals("datetime(6)", columnType("workspace_routes", "heartbeat_at"));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'workspace_routes'
                  AND (column_comment IS NULL OR column_comment = '')
                """, Integer.class));
        String tableComment = jdbc.queryForObject("""
                SELECT table_comment FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'workspace_routes'
                """, String.class);
        assertTrue(tableComment != null && tableComment.contains("工作区路由"));
        assertEquals(1, indexCount("workspace_routes", "uk_workspace_routes_hostname", true));
        assertEquals(2, indexCount("workspace_routes", "idx_workspace_routes_instance", false));
        assertEquals("bigint unsigned", columnType("workspaces", "revocation_epoch"));
        assertEquals("NO", nullable("workspaces", "revocation_epoch"));
        assertEquals("0", columnDefault("workspaces", "revocation_epoch"));
        assertTrue(columnComment("workspaces", "revocation_epoch").contains("跨实例撤权代次"));
        assertEquals("int unsigned", columnType("cluster_instance_evictions", "removed_workspace_routes"));
        assertEquals("0", columnDefault("cluster_instance_evictions", "removed_workspace_routes"));
        assertFalse(columnComment("cluster_instance_evictions", "removed_workspace_routes").isBlank());
    }

    @Test
    void dualInstanceRouteClaimEvictionAndCrossInstanceRevocationWorkOnMySql() {
        jdbc.update("INSERT INTO cluster_instances(instance_id,started_at,heartbeat_at) VALUES (?,?,?)",
                identityA.id(), java.time.LocalDateTime.of(2026, 12, 16, 10, 0),
                java.time.LocalDateTime.of(2026, 12, 16, 10, 0));
        jdbc.update("INSERT INTO cluster_instances(instance_id,started_at,heartbeat_at) VALUES (?,?,?)",
                identityB.id(), java.time.LocalDateTime.of(2026, 12, 16, 10, 0),
                java.time.LocalDateTime.of(2026, 12, 16, 10, 0));
        workspaceId = serviceA.register(PROJECT, SERVER, ADMIN, "Routing IT", SLUG, false, null).id();
        String ticketA = serviceA.issue(PROJECT, workspaceId).ticket();
        serviceA.exchange(HOST, CONSOLE, ticketA);
        assertEquals(identityA.id(), jdbc.queryForObject(
                "SELECT instance_id FROM workspace_routes WHERE workspace_id = ?", String.class, workspaceId));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT revocation_epoch FROM workspace_routes WHERE workspace_id = ?", Long.class, workspaceId));
        assertTrue(serviceA.resolveRoute(HOST).ownerLive());

        jdbc.update("UPDATE cluster_instances SET heartbeat_at = ? WHERE instance_id = ?",
                java.time.LocalDateTime.of(2026, 12, 16, 9, 0), identityA.id());
        assertFalse(serviceA.resolveRoute(HOST).ownerLive());
        var eviction = registryB.evict(identityA.id(), UUID.randomUUID());
        assertEquals(1, eviction.removedWorkspaceRoutes());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM workspace_routes WHERE instance_id = ?", Integer.class, identityA.id()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT removed_workspace_routes FROM cluster_instance_evictions WHERE event_id = ?",
                Integer.class, eviction.eventId()));

        String ticketB = serviceB.issue(PROJECT, workspaceId).ticket();
        String sessionB = serviceB.exchange(HOST, CONSOLE, ticketB);
        serviceB.authorize(HOST, sessionB);
        assertEquals(identityB.id(), jdbc.queryForObject(
                "SELECT instance_id FROM workspace_routes WHERE workspace_id = ?", String.class, workspaceId));
        assertTrue(serviceB.resolveRoute(HOST).ownerLive());

        serviceA.disable(PROJECT, workspaceId);
        assertEquals(1L, jdbc.queryForObject(
                "SELECT revocation_epoch FROM workspaces WHERE id = ?", Long.class, workspaceId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM workspace_routes WHERE workspace_id = ?", Integer.class, workspaceId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM workspace_credentials WHERE workspace_id = ?", Integer.class, workspaceId));
        BusinessException unauthorized = assertThrows(BusinessException.class,
                () -> serviceB.authorize(HOST, sessionB));
        assertEquals(ErrorCode.UNAUTHORIZED, unauthorized.getErrorCode());
        BusinessException notFound = assertThrows(BusinessException.class,
                () -> serviceB.resolveRoute(HOST));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, notFound.getErrorCode());
    }

    private String columnType(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String nullable(String table, String column) {
        return jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String columnDefault(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String columnComment(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_comment FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private Integer indexCount(String table, String index, boolean unique) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ? AND non_unique = ?
                """, Integer.class, table, index, unique ? 0 : 1);
    }

    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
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
