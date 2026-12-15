package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ClusterInstancesMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ClusterInstancesMySqlValidationIT {
    private static final long SERVER = 910030001L;
    private static final long ADMIN = 910030002L;

    @Autowired
    private JdbcTemplate jdbc;

    private ClusterInstanceIdentity identity;
    private ClusterInstanceRegistry registry;
    private String staleInstanceId;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO servers (id,name,host,ssh_host,ssh_user,ssh_auth_type,deleted)
                VALUES (?, 'cluster-it', '127.0.0.1', '127.0.0.1', 'cloide', 'password', 0)
                """, SERVER);
        identity = new ClusterInstanceIdentity();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ADMIN, "cluster-admin", "admin", "approved", null, null));
        registry = new ClusterInstanceRegistry(identity, jdbc,
                Clock.fixed(Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC), access);
    }

    @AfterEach
    void cleanup() {
        if (jdbc == null) return;
        String id = identity == null ? "" : identity.id();
        String stale = staleInstanceId == null ? "" : staleInstanceId;
        jdbc.update("DELETE FROM cluster_instance_evictions WHERE instance_id IN (?, ?)", id, stale);
        jdbc.update("DELETE FROM node_connection_owners WHERE instance_id IN (?, ?) OR server_id = ?", id, stale, SERVER);
        jdbc.update("DELETE FROM node_dispatch_leases WHERE holder IN (?, ?) OR server_id = ?", id, stale, SERVER);
        jdbc.update("DELETE FROM cluster_instances WHERE instance_id IN (?, ?)", id, stale);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
    }

    @Test
    void v107CreatesClusterInstanceTableWithMySqlTypesAndIndex() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '107' AND success = 1",
                Integer.class));
        assertEquals(4, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'cluster_instances'
                """, Integer.class));
        assertEquals("char(36)", columnType("instance_id"));
        assertEquals("datetime(6)", columnType("started_at"));
        assertEquals("datetime(6)", columnType("heartbeat_at"));
        assertEquals("datetime(6)", columnType("stopped_at"));
        assertEquals("YES", nullable("stopped_at"));
        assertEquals(1, indexCount("idx_cluster_instances_heartbeat"));
    }

    @Test
    void registryRecordsHeartbeatAndCountsOwnershipAndLeaseRowsOnMySql() {
        registry.register();
        jdbc.update("""
                INSERT INTO node_connection_owners(server_id,instance_id,session_id,claimed_at)
                VALUES (?,?,'session-1','2026-12-15 13:00:00')
                """, SERVER, identity.id());
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id,holder,leased_until)
                VALUES (?,?,'2026-12-15 13:10:00')
                """, SERVER, identity.id());
        List<ClusterInstanceRegistry.Instance> rows = registry.instances();
        var instance = rows.stream().filter(row -> row.instanceId().equals(identity.id()))
                .findFirst().orElseThrow();
        assertEquals("2026-12-15T13:00:00Z", instance.startedAt());
        assertTrue(instance.live());
        assertEquals(1, instance.ownedNodes());
        assertEquals(1, instance.activeLeases());
        registry.heartbeat();
        assertEquals(java.time.LocalDateTime.of(2026, 12, 15, 13, 0), jdbc.queryForObject(
                "SELECT heartbeat_at FROM cluster_instances WHERE instance_id = ?",
                java.time.LocalDateTime.class, identity.id()));
        registry.stop();
        instance = registry.instances().stream().filter(row -> row.instanceId().equals(identity.id()))
                .findFirst().orElseThrow();
        assertFalse(instance.live());
        assertEquals("2026-12-15T13:00:00Z", instance.stoppedAt());
    }

    @Test
    void v108CreatesEvictionAuditTableWithMySqlTypesAndIndexes() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '108' AND success = 1",
                Integer.class));
        assertEquals(9, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'cluster_instance_evictions'
                """, Integer.class));
        assertEquals("char(36)", columnType("cluster_instance_evictions", "event_id"));
        assertEquals("char(36)", columnType("cluster_instance_evictions", "instance_id"));
        assertEquals("bigint", columnType("cluster_instance_evictions", "actor_id"));
        assertEquals("char(36)", columnType("cluster_instance_evictions", "request_id"));
        assertEquals("int unsigned", columnType("cluster_instance_evictions", "removed_owners"));
        assertEquals("int unsigned", columnType("cluster_instance_evictions", "removed_workspace_routes"));
        assertEquals("datetime(6)", columnType("cluster_instance_evictions", "created_at"));
        assertEquals(2, indexCount("cluster_instance_evictions", "uk_cluster_instance_evictions_request", true));
        assertEquals(2, indexCount("cluster_instance_evictions", "idx_cluster_instance_evictions_instance", false));
    }

    @Test
    void evictsStaleInstanceAndReleasesOwnershipAndLeaseRowsOnMySql() {
        registry.register();
        staleInstanceId = java.util.UUID.randomUUID().toString();
        var old = java.time.LocalDateTime.of(2026, 12, 15, 12, 0);
        jdbc.update("INSERT INTO cluster_instances(instance_id,started_at,heartbeat_at) VALUES (?,?,?)",
                staleInstanceId, old, old);
        jdbc.update("""
                INSERT INTO node_connection_owners(server_id,instance_id,session_id,claimed_at)
                VALUES (?,?,'stale-session','2026-12-15 12:00:00')
                """, SERVER, staleInstanceId);
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id,holder,leased_until)
                VALUES (?,?,'2026-12-15 12:10:00')
                """, SERVER, staleInstanceId);
        java.util.UUID request = java.util.UUID.randomUUID();
        var eviction = registry.evict(staleInstanceId, request);
        assertEquals(1, eviction.removedOwners());
        assertEquals(1, eviction.removedLeases());
        assertEquals(ADMIN, eviction.actorId());
        assertEquals("2026-12-15T13:00:00Z", eviction.createdAt());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM node_connection_owners WHERE instance_id=?", Integer.class, staleInstanceId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM node_dispatch_leases WHERE holder=?", Integer.class, staleInstanceId));
        assertEquals(eviction, registry.evict(staleInstanceId, request));
        assertTrue(registry.evictions().stream().anyMatch(item -> item.eventId().equals(eviction.eventId())));
    }

    private String columnType(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private Integer indexCount(String table, String index, boolean unique) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ? AND non_unique = ?
                """, Integer.class, table, index, unique ? 0 : 1);
    }

    private String columnType(String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'cluster_instances' AND column_name = ?
                """, String.class, column);
    }

    private String nullable(String column) {
        return jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'cluster_instances' AND column_name = ?
                """, String.class, column);
    }

    private Integer indexCount(String index) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'cluster_instances' AND index_name = ?
                """, Integer.class, index);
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
