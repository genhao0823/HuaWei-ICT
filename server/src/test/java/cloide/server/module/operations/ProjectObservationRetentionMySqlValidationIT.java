package cloide.server.module.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V113 表/列注释/索引与真实 MySQL 上的运行观测保留清理。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ProjectObservationRetentionMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ProjectObservationRetentionMySqlValidationIT {
    private static final long PROJECT = 910130001L;
    private static final long OTHER_PROJECT = 910130002L;
    private static final long ACTOR = 910130003L;
    private static final long SERVER = 910130004L;
    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    private ProjectObservationRetentionService retentions;

    @BeforeEach
    void open() {
        cleanup();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ACTOR, "operator", "user", "approved", null, null));
        retentions = new ProjectObservationRetentionService(jdbc, access,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_runtime_observations WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM project_observation_retentions WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM project_alert_diagnoses WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
    }

    @Test
    void v113CreatesObservationRetentionTableAndIndexOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '113' AND success = 1", Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_observation_retentions'
                """, Integer.class));
        assertEquals("项目应用运行观测保留策略", jdbc.queryForObject("""
                SELECT table_comment FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_observation_retentions'
                """, String.class));
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_observation_retentions'
                ORDER BY ordinal_position
                """, String.class);
        assertEquals(List.of("project_id", "retention_days", "updated_by", "updated_at"), columns);
        List<String> comments = jdbc.queryForList("""
                SELECT column_comment FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_observation_retentions'
                ORDER BY ordinal_position
                """, String.class);
        assertEquals(List.of("所属项目", "运行观测保留天数（1 到 3650）",
                "最近配置该策略的项目负责人或平台管理员", "UTC 最近配置时间"), comments);
        assertEquals("int", columnType("project_observation_retentions", "retention_days"));
        assertEquals("datetime(6)", columnType("project_observation_retentions", "updated_at"));
        List<String> indexColumns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_runtime_observations'
                  AND index_name = 'idx_project_runtime_observations_retention'
                ORDER BY seq_in_index
                """, String.class);
        assertEquals(List.of("project_id", "observed_at", "id"), indexColumns);
        Integer nonUnique = jdbc.queryForObject("""
                SELECT MAX(non_unique) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_runtime_observations'
                  AND index_name = 'idx_project_runtime_observations_retention'
                """, Integer.class);
        assertEquals(1, nonUnique);
    }

    @Test
    void policyUpsertAndCleanupRemoveExpiredRowsWhileKeepingFreshRowsAndFrozenExcerptOnMySql() {
        String expired = observation(PROJECT, "2026-11-01T00:00:00");
        String fresh = observation(PROJECT, "2026-12-10T00:00:00");
        String unconfigured = observation(OTHER_PROJECT, "2026-11-01T00:00:00");
        String excerpt = "ERROR payment failed password=[secret]";
        diagnosis(PROJECT, excerpt);

        assertEquals(30, retentions.set(PROJECT, 30).retentionDays());
        assertEquals(30, retentions.set(PROJECT, 30).retentionDays());
        assertEquals(30, retentions.get(PROJECT).retentionDays());

        var result = retentions.cleanupExpired();

        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 1, 1), result);
        assertEquals(0, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", expired));
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", fresh));
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", unconfigured));
        assertEquals(1, count("SELECT COUNT(*) FROM project_alert_diagnoses WHERE project_id=?", PROJECT));
        assertEquals(excerpt, jdbc.queryForObject(
                "SELECT runtime_excerpt FROM project_alert_diagnoses WHERE project_id=?", String.class, PROJECT));
        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 0, 0), retentions.cleanupExpired());
        assertEquals(null, retentions.clear(PROJECT).retentionDays());
        assertEquals(null, retentions.get(PROJECT).retentionDays());
    }

    private String observation(long project, String observedAt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runtime_observations
                  (observation_id,project_id,server_id,environment,service,kind,numeric_value,log_excerpt,
                   observed_at,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, project, SERVER, "test", "api", "backlog", 1, null,
                LocalDateTime.parse(observedAt), LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        return id;
    }

    private void diagnosis(long project, String excerpt) {
        jdbc.update("""
                INSERT INTO project_alert_diagnoses
                  (diagnosis_id,project_id,alert_id,request_id,actor_id,release_id,service,commit_sha,
                   suggested_action,summary,rationale,source,status,action_id,decision_request_id,decided_by,
                   created_at,decided_at,runtime_excerpt)
                VALUES (?,?,?,?,?,NULL,NULL,NULL,'observe',?,?,'rules','drafted',NULL,NULL,NULL,?,NULL,?)
                """, UUID.randomUUID().toString(), project, 51, UUID.randomUUID().toString(), ACTOR,
                "Observation summary", "Observation rationale", LocalDateTime.ofInstant(NOW, ZoneOffset.UTC),
                excerpt);
    }

    private String columnType(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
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
