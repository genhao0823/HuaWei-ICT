package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/** 在显式隔离 MySQL 库中验证 V94 审批有效期列、过期扫描和读取 mappers 的方言行为。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = CodingApprovalExpiryMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class CodingApprovalExpiryMySqlValidationIT {
    private static final long PROJECT = 990102L, NODE = 990103L, USER = 990104L;
    @Autowired
    private JdbcTemplate jdbc;
    private CodingService service;

    @BeforeEach
    void open() {
        cleanup();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(USER, "developer", "user", "approved", null, null));
        service = new CodingService(jdbc, access, new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-15T10:40:00Z"), ZoneOffset.UTC),
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), null);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_coding_tasks WHERE project_id=?", PROJECT);
    }

    @Test
    void v94AddsApprovalExpiryColumnsAndIndexOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '94' AND success = 1", Integer.class));
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                  AND column_name IN ('approval_requested_at','approval_expires_at')
                """, String.class);
        assertEquals(List.of("approval_expires_at", "approval_requested_at"), columns.stream().sorted().toList());
        List<String> indexes = jdbc.queryForList("""
                SELECT DISTINCT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                """, String.class);
        assertEquals(true, indexes.contains("idx_coding_approval_expiry"));
    }

    @Test
    void expiredApprovalIsDeclinedOnMySqlBeforeNodePoll() {
        String taskId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_coding_tasks
                  (task_id,project_id,server_id,created_by,request_id,repository,base_sha,prompt,permission_mode,
                   plan_only,status,worker_id,last_seq,approval_id,approval_requested_at,approval_expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,FALSE,'awaiting_approval',?,2,?,?,?)
                """, taskId, PROJECT, NODE, USER, UUID.randomUUID().toString(), "orders", "a".repeat(40),
                "edit", "build", UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), LocalDateTime.of(2026, 12, 15, 10, 0),
                LocalDateTime.of(2026, 12, 15, 10, 30));

        service.expireLeases();
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT approval_decision FROM project_coding_tasks WHERE task_id=?", Boolean.class, taskId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_coding_tasks
                WHERE task_id=? AND status='awaiting_approval' AND approval_requested_at IS NOT NULL
                """, Integer.class, taskId));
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
