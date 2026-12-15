package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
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
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RecoveryLedgerMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class RecoveryLedgerMySqlValidationIT {
    private static final long PROJECT = 910010001L;
    private static final long SERVER = 910010002L;
    private static final long ADMIN = 910010003L;
    private static final long SECOND_SERVER = 910010004L;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO project_connection_checks(check_id,project_id,dependency_id,request_id,actor_id,
                  app_server_id,listen_host,listen_port,status,deadline,created_at)
                VALUES (?,?,7,?,2,?,'10.0.0.4',5432,'accepted','2026-12-15 12:10:00','2026-12-15 12:00:00')
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), SERVER);
        jdbc.update("""
                INSERT INTO project_connection_checks(check_id,project_id,dependency_id,request_id,actor_id,
                  app_server_id,listen_host,listen_port,status,deadline,created_at,finished_at)
                VALUES (?,?,7,?,2,?,'10.0.0.4',5432,'succeeded','2026-12-15 12:10:00','2026-12-15 11:40:00',
                        '2026-12-15 11:40:30')
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), SERVER);
        jdbc.update("""
                INSERT INTO project_connection_auth_checks(check_id,project_id,dependency_id,request_id,actor_id,
                  middleware_server_id,instance_id,kind,status,deadline,created_at,accepted_at)
                VALUES (?,?,7,?,2,?,1,'postgres','accepted','2026-12-15 12:10:00',
                        '2026-12-15 12:00:00','2026-12-15 12:00:05')
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), SERVER);
        jdbc.update("""
                INSERT INTO project_connection_auth_checks(check_id,project_id,dependency_id,request_id,actor_id,
                  middleware_server_id,instance_id,kind,status,deadline,created_at,finished_at)
                VALUES (?,?,7,?,2,?,1,'postgres','succeeded','2026-12-15 12:10:00',
                        '2026-12-15 11:40:00','2026-12-15 11:40:30')
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), SERVER);
        jdbc.update("""
                INSERT INTO node_connection_owners(server_id,instance_id,session_id,claimed_at)
                VALUES (?,'instance-live','session-live','2026-12-15 12:00:00'),
                       (?,'instance-old','session-old','2026-12-15 11:50:00')
                """, SERVER, SECOND_SERVER);
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id,holder,leased_until)
                VALUES (?,'instance-live','2026-12-15 12:10:00'),
                       (?,'instance-old','2026-12-15 11:55:00')
                """, SERVER, SECOND_SERVER);
        jdbc.update("""
                INSERT INTO server_drains(server_id,requested_by,requested_at)
                VALUES (?,2,'2026-12-15 12:00:00')
                """, SERVER);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM server_drains WHERE server_id = ?", SERVER);
        jdbc.update("DELETE FROM node_dispatch_leases WHERE server_id IN (?, ?)", SERVER, SECOND_SERVER);
        jdbc.update("DELETE FROM node_connection_owners WHERE server_id IN (?, ?)", SERVER, SECOND_SERVER);
        jdbc.update("DELETE FROM project_connection_auth_checks WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_connection_checks WHERE project_id = ?", PROJECT);
    }

    @Test
    void v100AddsRecoveryIndexOnProjectConnectionChecks() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '100' AND success = 1",
                Integer.class));
        assertEquals(3, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_connection_checks'
                  AND index_name = 'idx_project_connection_checks_recovery'
                """, Integer.class));
    }

    @Test
    void v105AddsRecoveryIndexOnProjectConnectionAuthChecks() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '105' AND success = 1",
                Integer.class));
        assertEquals(3, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_connection_auth_checks'
                  AND index_name = 'idx_project_connection_auth_checks_recovery'
                """, Integer.class));
    }

    @Test
    void ledgerIncludesOpenConnectionChecksAndActiveDrainsOnMySql() {
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        var service = new RecoveryLedgerService(jdbc, access, true,
                Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC));
        var ledger = service.read();
        String latest = jdbc.queryForObject("""
                SELECT version FROM flyway_schema_history WHERE success = 1
                ORDER BY installed_rank DESC LIMIT 1
                """, String.class);
        assertEquals(latest, ledger.footprint().schemaVersion());
        assertEquals(1, ledger.connectionChecks().total());
        assertFalse(ledger.connectionChecks().truncated());
        var check = ledger.connectionChecks().items().getFirst();
        assertEquals(PROJECT, check.projectId());
        assertEquals(SERVER, check.serverId());
        assertEquals("accepted", check.status());
        assertEquals("dependency 7", check.detail());
        assertEquals(1, ledger.authChecks().total());
        assertFalse(ledger.authChecks().truncated());
        var auth = ledger.authChecks().items().getFirst();
        assertEquals(PROJECT, auth.projectId());
        assertEquals(SERVER, auth.serverId());
        assertEquals("accepted", auth.status());
        assertEquals("dependency 7", auth.detail());
        assertEquals(1, ledger.nodeDrains().total());
        assertTrue(ledger.nodeDrains().items().stream().anyMatch(
                drain -> drain.serverId() == SERVER && drain.requestedAt().equals("2026-12-15T12:00:00Z")));
        assertTrue(ledger.connectionOwners().total() >= 2);
        var owner = ledger.connectionOwners().items().stream()
                .filter(item -> item.serverId() == SERVER).findFirst().orElseThrow();
        assertEquals("instance-live", owner.instanceId());
        assertEquals("2026-12-15T12:00:00Z", owner.claimedAt());
        var oldOwner = ledger.connectionOwners().items().stream()
                .filter(item -> item.serverId() == SECOND_SERVER).findFirst().orElseThrow();
        assertEquals("instance-old", oldOwner.instanceId());
        assertTrue(ledger.dispatchLeases().total() >= 2);
        var liveLease = ledger.dispatchLeases().items().stream()
                .filter(item -> item.serverId() == SERVER).findFirst().orElseThrow();
        assertEquals("instance-live", liveLease.holder());
        assertFalse(liveLease.expired());
        var staleLease = ledger.dispatchLeases().items().stream()
                .filter(item -> item.serverId() == SECOND_SERVER).findFirst().orElseThrow();
        assertEquals("instance-old", staleLease.holder());
        assertTrue(staleLease.expired());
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
