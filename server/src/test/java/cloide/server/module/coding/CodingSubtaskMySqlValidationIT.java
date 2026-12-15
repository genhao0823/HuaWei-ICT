package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 在显式隔离 MySQL 库中验证 V111 的父子列/索引，以及权限收窄与多层级联取消。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = CodingSubtaskMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class CodingSubtaskMySqlValidationIT {
    private static final long PROJECT = 910012001L, NODE = 910012002L, USER = 910012003L;
    private static final String BASE_SHA = "a".repeat(40);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T10:40:00Z"), ZoneOffset.UTC);

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    private TransactionTemplate tx;
    private CodingService service;

    @BeforeEach
    void open() {
        cleanup();
        tx = new TransactionTemplate(transactionManager);
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(USER, "developer", "user", "approved", null, null));
        service = new CodingService(jdbc, access, new ObjectMapper(), CLOCK,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), null);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("""
                DELETE FROM project_coding_events
                WHERE task_id IN (SELECT task_id FROM project_coding_tasks WHERE project_id=?)
                """, PROJECT);
        jdbc.update("""
                DELETE FROM project_coding_decisions
                WHERE task_id IN (SELECT task_id FROM project_coding_tasks WHERE project_id=?)
                """, PROJECT);
        jdbc.update("DELETE FROM project_coding_tasks WHERE project_id=?", PROJECT);
    }

    @Test
    void v111AddsParentTaskColumnAndIndexOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '111' AND success = 1", Integer.class));
        String columnType = jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                  AND column_name = 'parent_task_id'
                """, String.class);
        assertNotNull(columnType);
        assertEquals("char(36)", columnType.toLowerCase(Locale.ROOT));
        assertEquals("YES", jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                  AND column_name = 'parent_task_id'
                """, String.class));
        String comment = jdbc.queryForObject("""
                SELECT column_comment FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                  AND column_name = 'parent_task_id'
                """, String.class);
        assertNotNull(comment);
        assertTrue(comment.contains("父编码任务标识"));
        List<String> indexColumns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_coding_tasks'
                  AND index_name = 'idx_coding_parent'
                ORDER BY seq_in_index
                """, String.class);
        assertEquals(List.of("project_id", "parent_task_id", "created_at"), indexColumns);
    }

    @Test
    void subtaskNarrowingAndWideningEnforcedOnMySqlTransactions() {
        CodingService.Task yolo = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "yolo", "yolo", false, null, null));
        CodingService.Task guarded = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "guarded", "guarded", null, null,
                UUID.fromString(yolo.taskId())));
        assertEquals("guarded", guarded.mode());
        assertEquals(yolo.taskId(), guarded.parentTaskId());
        assertEquals(yolo.taskId(), jdbc.queryForObject(
                "SELECT parent_task_id FROM project_coding_tasks WHERE task_id=?", String.class,
                guarded.taskId()));
        CodingService.Task build = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "build", "build", null, null,
                UUID.fromString(guarded.taskId())));
        assertEquals("build", build.mode());

        CodingService.Task buildParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "build-parent", "build", false, null, null));
        var wider = assertThrows(BusinessException.class, () -> create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "wider", "guarded", null, null,
                UUID.fromString(buildParent.taskId()))));
        assertEquals(ErrorCode.FORBIDDEN, wider.getErrorCode());
        assertEquals("mode_wider_than_parent",
                ((CodingService.PermissionNarrowing) wider.getData()).reason());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_coding_tasks WHERE parent_task_id=?", Integer.class,
                buildParent.taskId()));

        CodingService.Task planParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "plan-parent", "yolo", true, null, null));
        var planWiden = assertThrows(BusinessException.class, () -> create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "plan-widen", "build", false, null,
                UUID.fromString(planParent.taskId()))));
        assertEquals(ErrorCode.FORBIDDEN, planWiden.getErrorCode());
        assertEquals("plan_only_parent_forbids_write",
                ((CodingService.PermissionNarrowing) planWiden.getData()).reason());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_coding_tasks WHERE parent_task_id=?", Integer.class,
                planParent.taskId()));
    }

    @Test
    void cancellingParentCascadesMultiLevelOnMySqlTransactions() {
        CodingService.Task root = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root", "build", false, null, null));
        CodingService.Task level1 = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "level1", null, null, null,
                UUID.fromString(root.taskId())));
        CodingService.Task level2 = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "level2", null, null, null,
                UUID.fromString(level1.taskId())));
        CodingService.Task level3 = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "level3", null, null, null,
                UUID.fromString(level2.taskId())));
        jdbc.update("UPDATE project_coding_tasks SET status='running' WHERE task_id=?", root.taskId());
        jdbc.update("UPDATE project_coding_tasks SET status='running' WHERE task_id=?", level1.taskId());
        jdbc.update("UPDATE project_coding_tasks SET status='awaiting_approval' WHERE task_id=?", level2.taskId());

        CodingService.Task cancelled = tx.execute(ignored ->
                service.cancel(PROJECT, UUID.fromString(root.taskId())));
        assertEquals("cancelling", cancelled.status());
        assertEquals("cancelling", service.get(PROJECT, UUID.fromString(level1.taskId())).status());
        assertEquals("cancelling", service.get(PROJECT, UUID.fromString(level2.taskId())).status());
        assertEquals("cancelled", service.get(PROJECT, UUID.fromString(level3.taskId())).status());
    }

    private CodingService.Task create(CodingController.Create body) {
        return tx.execute(ignored -> service.create(PROJECT, body));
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
