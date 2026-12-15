package cloide.server.module.auth.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.auth.service.UserService;
import java.nio.charset.StandardCharsets;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V90 组角色表结构、字节主键和登录同步 SQL。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = OidcGroupRoleMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class OidcGroupRoleMySqlValidationIT {
    private static final long PROJECT = 990094L, USER = 990095L, ADMIN = 990096L;

    @Autowired
    private JdbcTemplate jdbc;

    private OidcSettings settings;
    private OidcAccounts accounts;

    @BeforeEach
    void open() {
        cleanup();
        settings = new OidcSettings(true, "https://idp.example.test", "https://idp.example.test/auth",
                "https://idp.example.test/token", "https://idp.example.test/jwks",
                "cloide", "secret", "https://console.example.test/", "groups");
        var sessions = mock(UserService.class);
        when(sessions.loginVerifiedIdentity(USER)).thenReturn(null);
        accounts = new OidcAccounts(jdbc, settings, mock(UserMapper.class), sessions,
                mock(ApplicationEventPublisher.class),
                Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
        jdbc.update("INSERT INTO projects(id,name) VALUES (?,?)", PROJECT, "oidc-mysql-it");
        jdbc.update("""
                INSERT INTO oidc_account_mappings(user_id,issuer,subject_id,assigned_by,assigned_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP(6))
                """, USER, bytes(settings.issuer), bytes("sub-mysql-it"), ADMIN);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_member_audit WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM oidc_granted_memberships WHERE user_id=?", USER);
        jdbc.update("DELETE FROM oidc_group_role_mappings WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM oidc_account_mappings WHERE user_id=?", USER);
        jdbc.update("DELETE FROM project_members WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM projects WHERE id=?", PROJECT);
    }

    @Test
    void v90CreatesGroupRoleTablesWithExpectedPrimaryKeysOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '90' AND success = 1", Integer.class));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN
                  ('oidc_group_role_mappings','oidc_granted_memberships')
                """, Integer.class));
        assertEquals("issuer,group_name,project_id", primaryKey("oidc_group_role_mappings"));
        assertEquals("project_id,user_id", primaryKey("oidc_granted_memberships"));
        assertTrue(jdbc.queryForList("""
                SELECT DISTINCT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'oidc_group_role_mappings'
                """, String.class).contains("idx_oidc_group_role_project"));
    }

    @Test
    void groupRoleUpsertAndLoginSyncUseMySqlDialect() {
        var first = accounts.upsertGroupRole("eng", PROJECT, "viewer", ADMIN);
        assertEquals("viewer", first.role());
        var updated = accounts.upsertGroupRole("eng", PROJECT, "developer", ADMIN);
        assertEquals("developer", updated.role());
        assertEquals(1, accounts.listGroupRoles().size());

        accounts.login("sub-mysql-it", List.of("eng"));
        assertEquals("developer", role());
        assertEquals(1, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM project_member_audit
                WHERE project_id=? AND user_id=? AND actor_type='oidc' AND action='grant' AND detail='eng'
                """, PROJECT, USER));

        accounts.removeGroupRole("eng", PROJECT);
        accounts.login("sub-mysql-it", List.of());
        assertEquals(0, count("SELECT COUNT(*) FROM project_members WHERE project_id=? AND user_id=?", PROJECT, USER));
        assertEquals(0, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM project_member_audit
                WHERE project_id=? AND user_id=? AND actor_type='oidc' AND action='revoke' AND from_role='developer'
                """, PROJECT, USER));
    }

    private String primaryKey(String table) {
        return String.join(",", jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = 'PRIMARY'
                ORDER BY seq_in_index
                """, String.class, table));
    }

    private String role() {
        return jdbc.queryForList("SELECT member_role FROM project_members WHERE project_id=? AND user_id=?",
                String.class, PROJECT, USER).stream().findFirst().orElse(null);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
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
