package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 库中验证 V63 对账列、复合索引，以及中控对账用到的到期筛选与退避更新方言。
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {"cloide.ai.enabled=false", "cloide.merge-build.reconcile-delay-ms=3600000"})
@ContextConfiguration(initializers = RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class MergeRunReconcileMySqlValidationIT {

    private static final long REMOTE_ID = 910000063L;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM project_merge_runs WHERE remote_id = ?", REMOTE_ID);
    }

    @Test
    void v63AddsReconcileColumnsAndCompositeIndex() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '63' AND success = 1", Integer.class));
        Map<String, Object> attempts = column("confirm_attempts");
        assertEquals("int", attempts.get("DATA_TYPE"));
        assertEquals("NO", attempts.get("IS_NULLABLE"));
        assertEquals("0", String.valueOf(attempts.get("COLUMN_DEFAULT")));
        assertEquals("datetime(6)", column("next_attempt_at").get("COLUMN_TYPE"));
        assertEquals("char(36)", column("sync_id").get("COLUMN_TYPE"));
        assertTrue(String.valueOf(column("status").get("COLUMN_COMMENT")).contains("syncing"));
        List<String> indexColumns = jdbcTemplate.queryForList("""
                SELECT COLUMN_NAME FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_merge_runs'
                  AND index_name = 'idx_project_merge_runs_reconcile' ORDER BY seq_in_index
                """, String.class);
        assertEquals(List.of("status", "next_attempt_at"), indexColumns);
    }

    @Test
    void dueSelectionAndBackoffUpdateBehaveOnMysql() {
        insertRun("11111111-1111-1111-1111-111111111111", 1, null);
        insertRun("22222222-2222-2222-2222-222222222222", 2, "2026-12-03 10:00:00.000000");
        insertRun("33333333-3333-3333-3333-333333333333", 3, "2026-12-03 12:00:00.000000");
        // 与 MergeRunReconciler.due 同一条件：NULL 表示尽快，到期包含边界。
        List<String> due = jdbcTemplate.queryForList("""
                SELECT id FROM project_merge_runs
                WHERE remote_id=? AND status='awaiting_confirmation'
                  AND (next_attempt_at IS NULL OR next_attempt_at<=?)
                ORDER BY updated_at, id LIMIT 20
                """, String.class, REMOTE_ID, "2026-12-03 10:00:00.000000");
        assertEquals(List.of("11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222"), due);
        int updated = jdbcTemplate.update("""
                UPDATE project_merge_runs SET confirm_attempts=?, next_attempt_at=?, updated_at=?
                WHERE id=? AND status=?
                """, 1, "2026-12-03 10:00:30.123456", "2026-12-03 10:00:00.000000",
                "11111111-1111-1111-1111-111111111111", "awaiting_confirmation");
        assertEquals(1, updated);
        assertEquals("2026-12-03 10:00:30.123456", jdbcTemplate.queryForObject("""
                SELECT DATE_FORMAT(next_attempt_at, '%Y-%m-%d %H:%i:%s.%f') FROM project_merge_runs WHERE id=?
                """, String.class, "11111111-1111-1111-1111-111111111111"));
        // 状态已被并发改走时，退避更新不覆盖。
        jdbcTemplate.update("UPDATE project_merge_runs SET status='queued' WHERE id=?",
                "22222222-2222-2222-2222-222222222222");
        assertEquals(0, jdbcTemplate.update("""
                UPDATE project_merge_runs SET confirm_attempts=1 WHERE id=? AND status='awaiting_confirmation'
                """, "22222222-2222-2222-2222-222222222222"));
    }

    private Map<String, Object> column(String name) {
        return jdbcTemplate.queryForMap("""
                SELECT DATA_TYPE, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT
                FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_merge_runs' AND column_name = ?
                """, name);
    }

    private void insertRun(String id, long pull, String nextAttemptAt) {
        jdbcTemplate.update("""
                INSERT INTO project_merge_runs
                  (id, project_id, remote_id, binding_generation, pull_number, merge_sha, policy_id, policy_version,
                   target_ref, server_id, service, executor_id, status, delivery_id, last_error, created_at,
                   updated_at, next_attempt_at)
                VALUES (?,1,?,1,?,NULL,1,1,'refs/heads/main',1,'orders',1,'awaiting_confirmation',?,
                        'merge_sha_missing','2026-12-03 09:00:00','2026-12-03 09:00:00',?)
                """, id, REMOTE_ID, pull, id, nextAttemptAt);
    }
}
