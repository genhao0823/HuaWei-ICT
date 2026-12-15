package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = GitHubCredentialMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class GitHubCredentialMySqlValidationIT {
    private static final long ACTOR = 910009801L;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM github_app_credential_checks WHERE actor_id = ?", ACTOR);
    }

    @Test
    void v98CreatesCredentialCheckTableWithMySqlTypesAndUniqueRequest() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '98' AND success = 1",
                Integer.class));
        assertEquals(10, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'github_app_credential_checks'
                """, Integer.class));
        assertEquals("char(36)", columnType("github_app_credential_checks", "check_id"));
        assertEquals("datetime(6)", columnType("github_app_credential_checks", "checked_at"));
        assertEquals("char(64)", columnType("github_app_credential_checks", "private_key_fingerprint"));
        assertEquals("varchar(64)", columnType("github_app_credential_checks", "webhook_secret_sources"));
        assertEquals("YES", nullable("github_app_credential_checks", "private_key_fingerprint"));
        List<String> uniques = jdbcTemplate.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'github_app_credential_checks'
                  AND non_unique = 0
                """, String.class);
        assertTrue(uniques.contains("uk_github_app_credential_checks_id"));
        assertTrue(uniques.contains("uk_github_app_credential_checks_request"));
    }

    @Test
    void checkPersistsAndReplaysOnMySql() {
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "admin", "admin", "approved", null, null));
        var github = mock(GitHubApp.class);
        when(github.inspectCredentials()).thenReturn(new GitHubApp.Credentials(true, true,
                "a".repeat(64), true, List.of("config", "file")));
        var clock = Clock.fixed(Instant.parse("2026-12-15T11:00:00Z"), ZoneOffset.UTC);
        var service = new GitHubCredentialService(jdbcTemplate, access, github, clock);
        UUID request = UUID.randomUUID();
        var first = service.check(request);
        assertEquals(true, first.appConfigured());
        assertEquals(List.of("config", "file"), first.webhookSecretSources());
        var replay = service.check(request);
        assertEquals(first.checkId(), replay.checkId());
        assertEquals(1, service.list().size());
        String requestText = request.toString();
        assertThrows(DuplicateKeyException.class, () -> jdbcTemplate.update("""
                INSERT INTO github_app_credential_checks
                  (check_id,actor_id,request_id,app_configured,private_key_readable,private_key_fingerprint,
                   webhook_secret_ready,webhook_secret_sources,checked_at)
                VALUES (?,?,?,?,?,?,?,?,NOW(6))
                """, UUID.randomUUID().toString(), ACTOR, requestText, 1, 1, "b".repeat(64), 1, "config"));
    }

    private String columnType(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String nullable(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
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
