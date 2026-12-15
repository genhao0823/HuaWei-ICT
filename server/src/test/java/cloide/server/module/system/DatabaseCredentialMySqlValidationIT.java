package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = DatabaseCredentialMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class DatabaseCredentialMySqlValidationIT {
    private static final long ACTOR = 910013001L;
    private static final String USER = "cloide_cred_rot";
    private static final String OLD = "OldRotatePass123!";
    private static final String NEW = "NewRotatePass456!";

    @Autowired
    private JdbcTemplate jdbc;

    @Value("${spring.datasource.url}")
    private String url;

    private Path secretFile;
    private HikariDataSource pool;
    private JdbcTemplate admin;

    @BeforeEach
    void setup() {
        String adminUser = System.getenv("DB_ADMIN_USER");
        String adminPassword = System.getenv("DB_ADMIN_PASSWORD");
        if (adminUser == null || adminUser.isBlank()) {
            adminUser = System.getenv("DB_USER");
            adminPassword = System.getenv("DB_PASSWORD");
        }
        admin = new JdbcTemplate(new DriverManagerDataSource(url, adminUser, adminPassword));
        cleanup();
        admin.execute("CREATE USER '" + USER + "'@'%' IDENTIFIED BY '" + OLD + "'");
        String database = admin.queryForObject("SELECT DATABASE()", String.class);
        if (database == null || !database.matches("[a-zA-Z0-9_]+")) {
            throw new IllegalStateException("unexpected validation database name");
        }
        admin.execute("GRANT SELECT ON `" + database + "`.* TO '" + USER + "'@'%'");
    }

    @AfterEach
    void close() throws Exception {
        if (pool != null) {
            pool.close();
            pool = null;
        }
        cleanup();
        if (secretFile != null) {
            Files.deleteIfExists(secretFile);
            secretFile = null;
        }
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM database_credential_rotations WHERE actor_id = ?", ACTOR);
        if (admin != null) {
            admin.execute("DROP USER IF EXISTS '" + USER + "'@'%'");
        }
    }

    @Test
    void v102CreatesDatabaseCredentialRotationAuditTableOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '102' AND success = 1", Integer.class));
        assertEquals(6, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'database_credential_rotations'
                """, Integer.class));
        assertEquals("char(36)", columnType("rotation_id"));
        assertEquals("datetime(6)", columnType("rotated_at"));
        Integer unique = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'database_credential_rotations'
                  AND index_name IN ('uk_database_credential_rotations_id',
                    'uk_database_credential_rotations_request') AND non_unique = 0
                """, Integer.class);
        assertEquals(2, unique);
    }

    @Test
    void reloadsRealHikariPoolAfterMysqlPasswordChange() throws Exception {
        secretFile = Files.createTempFile("cloide-db-rot", ".txt");
        Files.writeString(secretFile, OLD + "\n");
        pool = new HikariDataSource();
        pool.setPoolName("CredentialRotateValidationPool");
        pool.setDriverClassName("com.mysql.cj.jdbc.Driver");
        pool.setJdbcUrl(url);
        pool.setUsername(USER);
        pool.setPassword(OLD);
        pool.setMaximumPoolSize(1);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(5000);
        try (Connection connection = pool.getConnection()) {
            assertTrue(connection.isValid(2));
        }

        admin.execute("ALTER USER '" + USER + "'@'%' IDENTIFIED BY '" + NEW + "'");
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url, USER, OLD));

        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "admin", "admin", "approved", null, null));
        var service = new DatabaseCredentialService(pool, jdbc, access,
                Clock.fixed(Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC), secretFile.toString());
        Files.writeString(secretFile, NEW + "\n");
        UUID request = UUID.randomUUID();
        var rotated = service.reload(request);
        assertTrue(rotated.changed());
        assertNotNull(rotated.rotationId());
        try (Connection connection = pool.getConnection();
             var result = connection.createStatement().executeQuery("SELECT 1")) {
            assertTrue(connection.isValid(2));
            assertTrue(result.next());
            assertEquals(1, result.getInt(1));
        }
        assertEquals(rotated, service.reload(request));
        assertEquals(1, service.list().size());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM database_credential_rotations WHERE rotation_id = ?",
                Integer.class, rotated.rotationId()));
        assertFalse(rotated.rotationId().isBlank());
    }

    private String columnType(String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'database_credential_rotations'
                  AND column_name = ?
                """, String.class, column);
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
