package cloide.server.module.job;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V92 保留策略表结构、策略更新和过期日志清理 SQL。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RunLogRetentionMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class RunLogRetentionMySqlValidationIT {
    private static final long PROJECT = 990098L, ACTOR = 990099L;
    @Autowired
    private JdbcTemplate jdbc;
    private RunLogRetentionService retentions;

    @BeforeEach
    void open() {
        cleanup();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "operator", "user", "approved", null, null));
        retentions = new RunLogRetentionService(jdbc, access,
                Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_run_logs WHERE job_id IN (SELECT job_id FROM project_runs WHERE project_id=?)",
                PROJECT);
        jdbc.update("DELETE FROM project_acceptance_records WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM project_merge_runs WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM project_runs WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM project_run_log_retentions WHERE project_id=?", PROJECT);
    }

    @Test
    void v92CreatesRunLogRetentionTableOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '92' AND success = 1", Integer.class));
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_run_log_retentions'
                ORDER BY ordinal_position
                """, String.class);
        assertEquals(List.of("project_id", "retention_days", "updated_by", "updated_at"), columns);
    }

    @Test
    void policyUpsertAndCleanupUseMySqlWhileProtectingAcceptanceJob() {
        var uncited = job("2026-11-01T00:00:00", "succeeded");
        logs(uncited, 2);
        var accepted = job("2026-11-01T00:00:00", "succeeded");
        logs(accepted, 1);
        acceptance(accepted);
        var fresh = job("2026-12-10T00:00:00", "succeeded");
        logs(fresh, 1);

        retentions.set(PROJECT, 30);
        assertEquals(30, retentions.set(PROJECT, 30).retentionDays());
        var result = retentions.cleanupExpired();

        assertEquals(1, result.policies());
        assertEquals(1, result.jobsCleaned());
        assertEquals(2, result.logsDeleted());
        assertEquals(0, count("SELECT COUNT(*) FROM project_run_logs WHERE job_id=?", uncited));
        assertEquals(1, count("SELECT COUNT(*) FROM project_run_logs WHERE job_id=?", accepted));
        assertEquals(1, count("SELECT COUNT(*) FROM project_run_logs WHERE job_id=?", fresh));
        assertEquals(new RunLogRetentionService.Cleanup(1, 0, 0), retentions.cleanupExpired());
        assertEquals(null, retentions.clear(PROJECT).retentionDays());
    }

    private String job(String createdAt, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,request_id,project_id,created_by,server_id,repository,commit_sha,status,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, UUID.randomUUID().toString(), PROJECT, ACTOR, 13, "orders", "a".repeat(40), status,
                LocalDateTime.parse(createdAt));
        return id;
    }

    private void logs(String jobId, int count) {
        for (int seq = 1; seq <= count; seq++) {
            jdbc.update("INSERT INTO project_run_logs(job_id,seq,log_text) VALUES (?,?,?)", jobId, seq, "line " + seq);
        }
    }

    private void acceptance(String jobId) {
        String mergeRunId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,created_at,updated_at)
                VALUES (?,?,?,1,9,?,1,1,'refs/heads/main',13,'orders',?,'succeeded',?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, mergeRunId, PROJECT, 88L, "b".repeat(40), ACTOR, UUID.randomUUID().toString(), jobId);
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id,project_id,request_id,request_sha,created_by,merge_run_id,requirement_title,status,created_at)
                VALUES (?,?,?,?,?,?,?,'accepted',CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), "c".repeat(64), ACTOR,
                mergeRunId, "订单取消");
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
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
