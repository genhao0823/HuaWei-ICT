package cloide.server.module.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ProjectObservationMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ProjectObservationMySqlValidationIT {
    private static final long PROJECT = 910011001L;
    private static final long SERVER = 910011002L;
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("""
                INSERT INTO servers(id,name,host,ssh_host,ssh_port,ssh_user,ssh_auth_type)
                VALUES (?,?,?,?,22,'user','password')
                """, SERVER, "obs-it-" + SERVER, "host-" + SERVER, "host-" + SERVER);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_runtime_observations WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_nodes WHERE project_id = ? AND server_id = ?", PROJECT, SERVER);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
    }

    @Test
    void v101CreatesRuntimeObservationsAndDiagnosisColumnOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '101' AND success = 1",
                Integer.class));
        assertEquals(11, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_runtime_observations'
                """, Integer.class));
        assertEquals("char(36)", columnType("project_runtime_observations", "observation_id"));
        assertEquals("decimal(18,6)", columnType("project_runtime_observations", "numeric_value"));
        assertEquals("varchar(1200)", columnType("project_runtime_observations", "log_excerpt"));
        assertEquals("datetime(6)", columnType("project_runtime_observations", "observed_at"));
        assertEquals("YES", nullable("project_runtime_observations", "numeric_value"));
        assertEquals("YES", nullable("project_runtime_observations", "log_excerpt"));
        assertEquals("varchar(1200)", columnType("project_alert_diagnoses", "runtime_excerpt"));
        assertEquals("YES", nullable("project_alert_diagnoses", "runtime_excerpt"));
        Integer unique = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_runtime_observations'
                  AND index_name = 'uk_project_runtime_observations_id' AND non_unique = 0
                """, Integer.class);
        assertEquals(1, unique);
        Integer window = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_runtime_observations'
                  AND index_name = 'idx_project_runtime_observations_window'
                """, Integer.class);
        assertEquals(4, window);
    }

    @Test
    void nodeReportReplayAndDiagnosisExcerptWorkOnMySql() {
        jdbc.update("INSERT INTO project_nodes(project_id,server_id,environment) VALUES (?,?,'test')",
                PROJECT, SERVER);
        var service = new ProjectObservationService(jdbc, Clock.fixed(NOW, ZoneOffset.UTC));
        var error = observation("error_rate", new BigDecimal("12.5"), null, NOW.minusSeconds(900));
        var backlog = observation("backlog", new BigDecimal("42"), null, NOW.minusSeconds(600));
        var log = observation("node_log", null, "ERROR payment failed password=hunter2", NOW.minusSeconds(300));
        var batch = new ProjectObservationService.Batch(List.of(error, backlog, log));
        var first = service.report(SERVER, batch);
        assertEquals(3, first.accepted());
        assertEquals(0, first.replayed());
        var replay = service.report(SERVER, batch);
        assertEquals(0, replay.accepted());
        assertEquals(3, replay.replayed());
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_runtime_observations WHERE project_id = ?", Integer.class, PROJECT));
        String stored = jdbc.queryForObject("""
                SELECT log_excerpt FROM project_runtime_observations
                WHERE project_id = ? AND kind = 'node_log'
                """, String.class, PROJECT);
        assertTrue(stored.contains("password=[secret]"));
        assertFalse(stored.contains("hunter2"));

        var alert = new OperationsService.Alert(51L, SERVER, "test", "cpu", "warning", "unread",
                null, null, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), null);
        String excerpt = DiagnosisRuntimeExcerpt.load(jdbc, PROJECT, alert);
        assertTrue(excerpt.contains("error_rate api 12.5%"));
        assertTrue(excerpt.contains("backlog api 42"));
        assertTrue(excerpt.contains("node_log api"));
        assertFalse(excerpt.contains("hunter2"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_runtime_observations
                WHERE observation_id = ?
                """, Integer.class, error.observationId().toString()));
    }

    private ProjectObservationService.Observation observation(String kind, BigDecimal value, String text, Instant at) {
        return new ProjectObservationService.Observation(UUID.randomUUID(), PROJECT, "test", "api", kind,
                value, text, OffsetDateTime.ofInstant(at, ZoneOffset.UTC));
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
