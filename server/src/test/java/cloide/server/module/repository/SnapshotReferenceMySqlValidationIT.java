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
 * 在显式隔离 MySQL 库中验证 V54、V55 的快照引用列：测试作业与编码任务各新增可空的
 * repository_id、snapshot_id，紧跟在 repository 之后。存量行两列为空，沿用节点本地仓库语义。
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class SnapshotReferenceMySqlValidationIT {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** V54、V55 已在真实 MySQL 执行且成功。 */
    @Test
    void v54AndV55ShouldBeApplied() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version IN ('54','55') AND success = 1
                """, Integer.class);
        assertEquals(2, migrationCount);
    }

    /** 两张表的快照引用列可空、类型正确，并且位置紧跟 repository。 */
    @Test
    void snapshotReferenceColumnsShouldBeNullableAndFollowRepository() {
        for (String table : List.of("project_runs", "project_coding_tasks")) {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList("""
                    SELECT COLUMN_NAME, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE, ORDINAL_POSITION
                    FROM information_schema.columns
                    WHERE table_schema = DATABASE() AND table_name = ?
                      AND COLUMN_NAME IN ('repository','repository_id','snapshot_id')
                    ORDER BY ORDINAL_POSITION
                    """, table);

            assertEquals(3, columns.size(), table + " 应有 repository、repository_id、snapshot_id 三列");
            assertEquals(List.of("repository", "repository_id", "snapshot_id"),
                    columns.stream().map(column -> column.get("COLUMN_NAME")).toList(), table + " 列顺序");
            long repositoryPosition = ((Number) columns.get(0).get("ORDINAL_POSITION")).longValue();
            assertEquals(repositoryPosition + 1,
                    ((Number) columns.get(1).get("ORDINAL_POSITION")).longValue(), table + " repository_id 应紧跟 repository");
            assertEquals(repositoryPosition + 2,
                    ((Number) columns.get(2).get("ORDINAL_POSITION")).longValue(), table + " snapshot_id 应紧跟 repository_id");

            Map<String, Object> repositoryId = columns.get(1);
            assertEquals("bigint", repositoryId.get("DATA_TYPE"), table + " repository_id 类型");
            assertEquals("YES", repositoryId.get("IS_NULLABLE"), table + " repository_id 应可空");

            Map<String, Object> snapshotId = columns.get(2);
            assertEquals("char", snapshotId.get("DATA_TYPE"), table + " snapshot_id 类型");
            assertEquals(36L, ((Number) snapshotId.get("CHARACTER_MAXIMUM_LENGTH")).longValue(), table + " snapshot_id 长度");
            assertEquals("YES", snapshotId.get("IS_NULLABLE"), table + " snapshot_id 应可空");
        }
    }
}
