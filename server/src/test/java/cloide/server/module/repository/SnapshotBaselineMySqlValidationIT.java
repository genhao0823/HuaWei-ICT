package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 库中验证 A3 快照基线迁移 V54–V56 的列结构：测试作业、编码任务与工作区
 * 各新增可空的快照基线列，存量行保持为空；工作区另记当前基线的仓库、提交与绑定代次。
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class SnapshotBaselineMySqlValidationIT {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** V54、V55、V56 已在真实 MySQL 执行且成功。 */
    @Test
    void v54ToV56ShouldBeApplied() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version IN ('54','55','56') AND success = 1
                """, Integer.class);
        assertEquals(3, migrationCount);
    }

    /** 测试作业与编码任务的快照列可空、类型正确，并按 (project_id, snapshot_id) 建索引。 */
    @Test
    void runAndCodingSnapshotColumnsShouldBeNullableWithProjectIndex() {
        for (String table : List.of("project_runs", "project_coding_tasks")) {
            assertEquals("char(36)", columnType(table, "snapshot_id"), table + " snapshot_id 类型");
            assertEquals("YES", nullable(table, "snapshot_id"), table + " snapshot_id 应可空");
        }
        assertEquals("project_id,snapshot_id", indexColumns("project_runs", "idx_project_runs_snapshot"));
        assertEquals("project_id,snapshot_id", indexColumns("project_coding_tasks", "idx_coding_snapshot"));
    }

    /** 工作区的基线列全部可空：未绑定快照的工作区沿用旧行为，历史行不回填。V65 另记有上限的已跟踪差异。 */
    @Test
    void workspaceBaselineColumnsShouldBeNullable() {
        Map<String, String> expected = Map.ofEntries(
                Map.entry("snapshot_id", "char(36)"),
                Map.entry("repository_id", "bigint"),
                Map.entry("commit_sha", "char(40)"),
                Map.entry("binding_generation", "bigint unsigned"),
                Map.entry("working_tree_generation", "bigint"),
                Map.entry("working_tree_head", "char(40)"),
                Map.entry("working_tree_clean", "tinyint(1)"),
                Map.entry("working_tree_untracked", "int"),
                Map.entry("working_tree_summary", "varchar(1024)"),
                Map.entry("working_tree_diff", "mediumtext"),
                Map.entry("working_tree_diff_truncated", "tinyint(1)"),
                Map.entry("working_tree_untracked_files", "text"),
                Map.entry("working_tree_at", "datetime(6)"));
        expected.forEach((column, type) -> {
            assertEquals(type, columnType("workspaces", column), "workspaces." + column + " 类型");
            assertEquals("YES", nullable("workspaces", column), "workspaces." + column + " 应可空");
        });
        assertEquals("project_id,snapshot_id", indexColumns("workspaces", "idx_workspaces_snapshot"));
    }

    /** V56 的换基线幂等账本：按 (project_id, actor_id, request_id) 唯一，另按工作区追加查询。 */
    @Test
    void workspaceBaselineRequestLedgerShouldKeyOnProjectActorAndRequest() {
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'workspace_baseline_requests'
                """, Integer.class));
        assertEquals("project_id,actor_id,request_id",
                indexColumns("workspace_baseline_requests", "uk_workspace_baseline_requests_actor", true));
        assertEquals("workspace_id,id",
                indexColumns("workspace_baseline_requests", "idx_workspace_baseline_requests_workspace", false));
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

    private String indexColumns(String table, String index) {
        return indexColumns(table, index, false);
    }

    /** 索引的列组成；uniqueOnly 为真时只认唯一索引，查不到返回 null。 */
    private String indexColumns(String table, String index, boolean uniqueOnly) {
        return jdbcTemplate.queryForObject("""
                SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ? AND (? = 0 OR non_unique = 0)
                """, String.class, table, index, uniqueOnly ? 1 : 0);
    }
}
