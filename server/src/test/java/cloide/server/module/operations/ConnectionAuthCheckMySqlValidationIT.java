package cloide.server.module.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.security.AuthenticatedUser;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ConnectionAuthCheckMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ConnectionAuthCheckMySqlValidationIT {
    private static final long PROJECT = 910010401L;
    private static final long SERVER = 910010402L;
    private static final long ACTOR = 910010403L;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ConnectionAuthCheckService checks;

    private long instanceId;
    private long dependencyId;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO users (id, username, password_hash, role, review_status)
                VALUES (?, ?, ?, 'user', 'approved')
                """, ACTOR, "auth-it-" + ACTOR, "{noop}not-a-login");
        jdbc.update("""
                INSERT INTO servers (id, name, host, ssh_host, ssh_user, ssh_auth_type, deleted)
                VALUES (?, 'auth-it', '127.0.0.1', '127.0.0.1', 'cloide', 'password', 0)
                """, SERVER);
        jdbc.update("INSERT INTO projects (id, name) VALUES (?, ?)", PROJECT, "auth-check-mysql-it");
        jdbc.update("INSERT INTO project_members (project_id, user_id, member_role) VALUES (?, ?, 'developer')",
                PROJECT, ACTOR);
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id, server_id, name, kind, instance_path, created_by, created_at)
                VALUES (?, ?, 'orders-pg', 'postgres', '/srv/cloide/orders-pg', ?, CURRENT_TIMESTAMP(6))
                """, PROJECT, SERVER, ACTOR);
        instanceId = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id = ? AND name = 'orders-pg'",
                Long.class, PROJECT);
        jdbc.update("""
                INSERT INTO project_service_dependencies
                  (project_id, environment, service, instance_id, actor_id, recorded_at)
                VALUES (?, 'test', 'api', ?, ?, CURRENT_TIMESTAMP(6))
                """, PROJECT, instanceId, ACTOR);
        dependencyId = jdbc.queryForObject(
                "SELECT id FROM project_service_dependencies WHERE project_id = ? AND environment = 'test' AND service = 'api'",
                Long.class, PROJECT);
        var principal = new AuthenticatedUser(ACTOR, "user-" + ACTOR, "user", "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_connection_auth_checks WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_service_dependencies WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_middleware_instances WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_members WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM projects WHERE id = ?", PROJECT);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
        jdbc.update("DELETE FROM users WHERE id = ?", ACTOR);
    }

    @Test
    void v104CreatesAuthCheckTableWithMySqlTypesAndKeys() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '104' AND success = 1",
                Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_connection_auth_checks'
                """, Integer.class));
        assertEquals("char(36)", columnType("project_connection_auth_checks", "check_id"));
        assertEquals("char(36)", columnType("project_connection_auth_checks", "request_id"));
        assertEquals("tinyint", columnType("project_connection_auth_checks", "authenticated"));
        assertEquals("varchar(64)", columnType("project_connection_auth_checks", "detail"));
        assertEquals("datetime(6)", columnType("project_connection_auth_checks", "deadline"));
        assertEquals("datetime(6)", columnType("project_connection_auth_checks", "created_at"));
        assertEquals("datetime(6)", columnType("project_connection_auth_checks", "accepted_at"));
        assertEquals("datetime(6)", columnType("project_connection_auth_checks", "finished_at"));
        assertEquals("YES", nullable("project_connection_auth_checks", "authenticated"));
        assertEquals("YES", nullable("project_connection_auth_checks", "detail"));
        assertEquals("YES", nullable("project_connection_auth_checks", "accepted_at"));
        assertEquals("NO", nullable("project_connection_auth_checks", "deadline"));
        assertEquals(1, indexCount("project_connection_auth_checks", "uk_project_connection_auth_checks_id", true));
        assertEquals(3, indexCount("project_connection_auth_checks", "uk_project_connection_auth_checks_request", true));
        assertEquals(3, indexCount("project_connection_auth_checks", "idx_project_connection_auth_checks_node", false));
        String collation = jdbc.queryForObject("""
                SELECT table_collation FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_connection_auth_checks'
                """, String.class);
        assertTrue(collation.startsWith("utf8mb4"), collation);
    }

    @Test
    void recordDispatchAcceptFinishReplayAndExpiryWorkOnMySql() {
        UUID request = UUID.randomUUID();
        var created = checks.record(PROJECT, dependencyId, request);
        assertEquals("queued", created.status());
        assertEquals(SERVER, created.middlewareServerId());
        assertEquals(instanceId, created.instanceId());
        assertEquals("postgres", created.kind());
        assertNull(created.authenticated());
        assertEquals(created.checkId(), checks.record(PROJECT, dependencyId, request).checkId());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_connection_auth_checks WHERE project_id = ?", Integer.class, PROJECT));

        var dispatch = checks.next(SERVER).orElseThrow();
        assertEquals("middleware.auth_check", dispatch.type());
        assertEquals(created.checkId(), dispatch.payload().get("check_id"));
        assertEquals(PROJECT, dispatch.payload().get("project_id"));
        assertEquals("/srv/cloide/orders-pg", dispatch.payload().get("instance_path"));
        assertTrue(((String) dispatch.payload().get("deadline")).endsWith("Z"));
        checks.accepted(SERVER, created.checkId());
        assertEquals("accepted", checks.list(PROJECT, dependencyId).getFirst().status());
        checks.finish(SERVER, created.checkId(), false, "password authentication failed");
        checks.finish(SERVER, created.checkId(), false, "password authentication failed");
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> checks.finish(SERVER, created.checkId(), true, null));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, conflict.getErrorCode());
        var failed = checks.list(PROJECT, dependencyId).getFirst();
        assertEquals("failed", failed.status());
        assertEquals(false, failed.authenticated());
        assertEquals("password authentication failed", failed.detail());

        var second = checks.record(PROJECT, dependencyId, UUID.randomUUID());
        checks.next(SERVER).orElseThrow();
        checks.accepted(SERVER, second.checkId());
        checks.finish(SERVER, second.checkId(), true, "must be cleared");
        var succeeded = checks.list(PROJECT, dependencyId).getFirst();
        assertEquals("succeeded", succeeded.status());
        assertEquals(true, succeeded.authenticated());
        assertNull(succeeded.detail());

        var stale = checks.record(PROJECT, dependencyId, UUID.randomUUID());
        jdbc.update("""
                UPDATE project_connection_auth_checks SET deadline = ?
                WHERE check_id = ?
                """, LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10), stale.checkId());
        checks.expireStale();
        var uncertain = checks.list(PROJECT, dependencyId).getFirst();
        assertEquals("uncertain", uncertain.status());
        assertNull(uncertain.authenticated());
        assertEquals("deadline_exceeded", uncertain.detail());
    }

    @Test
    void drainingNodeCancelsQueuedAuthCheckOnMySql() {
        var waiting = checks.record(PROJECT, dependencyId, UUID.randomUUID());
        jdbc.update("INSERT INTO server_drains (server_id, requested_by, requested_at) VALUES (?, ?, CURRENT_TIMESTAMP(6))",
                SERVER, ACTOR);
        try {
            assertTrue(checks.next(SERVER).isEmpty());
            var cancelled = checks.list(PROJECT, dependencyId).getFirst();
            assertEquals(waiting.checkId(), cancelled.checkId());
            assertEquals("cancelled", cancelled.status());
            assertEquals("node_draining", cancelled.detail());
        } finally {
            jdbc.update("DELETE FROM server_drains WHERE server_id = ?", SERVER);
        }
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
