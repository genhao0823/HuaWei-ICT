package cloide.server.module.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.security.AuthenticatedUser;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = AgentTokenAuditMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AgentTokenAuditMySqlValidationIT {
    private static final long SERVER = 910020001L;
    private static final long ADMIN = 910020002L;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AgentTokenService tokens;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO servers (id,name,host,ssh_host,ssh_user,ssh_auth_type,deleted)
                VALUES (?, 'audit-it', '127.0.0.1', '127.0.0.1', 'cloide', 'password', 0)
                """, SERVER);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AuthenticatedUser(ADMIN, "audit-admin", "admin", "approved", null, null), null, List.of()));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        if (jdbc == null) return;
        jdbc.update("DELETE FROM agent_token_audit_events WHERE server_id = ?", SERVER);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
    }

    @Test
    void v106CreatesAuditTableWithoutTokenColumnsOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '106' AND success = 1",
                Integer.class));
        assertEquals(6, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'agent_token_audit_events'
                """, Integer.class));
        assertEquals("char(36)", columnType("event_id"));
        assertEquals("bigint unsigned", columnType("server_id"));
        assertEquals("varchar(16)", columnType("action"));
        assertEquals("bigint", columnType("actor_id"));
        assertEquals("datetime(6)", columnType("created_at"));
        assertEquals("NO", nullable("event_id"));
        assertEquals(1, indexCount("uk_agent_token_audit_event", true));
        assertEquals(2, indexCount("idx_agent_token_audit_server", false));
        assertFalse(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'agent_token_audit_events'
                """, String.class).stream().anyMatch(name -> name.contains("token") || name.contains("hash")));
    }

    @Test
    void lifecycleActionsWriteAuditRowsOnMySqlAndRevocationClosesClaim() {
        assertNotNull(tokens.register(SERVER).agentToken());
        assertNotNull(tokens.rotate(SERVER).agentToken());
        tokens.revoke(SERVER);
        var events = tokens.audit(SERVER);
        assertEquals(3, events.size());
        assertEquals("revoke", events.get(0).action());
        assertEquals("rotate", events.get(1).action());
        assertEquals("register", events.get(2).action());
        assertTrue(events.stream().allMatch(event -> event.actorId() == ADMIN));
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_token_audit_events WHERE server_id=?", Integer.class, SERVER));
        assertEquals("revoke", jdbc.queryForObject(
                "SELECT action FROM agent_token_audit_events WHERE server_id=? ORDER BY id DESC LIMIT 1",
                String.class, SERVER));
        assertEquals("revoked", jdbc.queryForObject("""
                SELECT CASE WHEN agent_token_revoked_at IS NOT NULL THEN 'revoked'
                            WHEN agent_token_hash IS NOT NULL THEN 'claimed'
                            ELSE 'unclaimed' END
                FROM servers WHERE id = ?
                """, String.class, SERVER));
    }

    private String columnType(String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'agent_token_audit_events' AND column_name = ?
                """, String.class, column);
    }

    private String nullable(String column) {
        return jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'agent_token_audit_events' AND column_name = ?
                """, String.class, column);
    }

    private Integer indexCount(String index, boolean unique) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'agent_token_audit_events'
                  AND index_name = ? AND non_unique = ?
                """, Integer.class, index, unique ? 0 : 1);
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
