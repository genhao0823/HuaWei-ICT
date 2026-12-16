package cloide.server.module.ai.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.module.ai.entity.AiHealthReportEntity;
import cloide.server.module.ai.model.AlertStatisticsAggregate;
import cloide.server.module.ai.model.MetricAggregates;
import cloide.server.module.ai.model.OfflineServerRow;
import cloide.server.module.ai.model.ServerInventoryAggregate;
import cloide.server.module.ai.model.TopAlertServerRow;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 库中验证 V34 AI 定时健康报告表的 DDL、report_date 唯一键、
 * UPSERT 幂等、聚合查询方言（GROUP BY + CASE + JOIN 软删排除）与过期清理边界。
 *
 * <p>该测试直接验证 MySQL 方言下的建表、唯一约束、ON DUPLICATE KEY UPDATE
 * 与聚合 SQL 行为，H2 Mapper 测试不承担这些方言相关行为的验证职责。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {"cloide.ai.enabled=true", "cloide.ai.report.enabled=true"})
@ContextConfiguration(initializers = AiHealthReportMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AiHealthReportMySqlValidationIT {

    private static final LocalDate REPORT_DATE = LocalDate.of(2026, 9, 10);
    private static final long TEST_SERVER_ID = 900021L;

    @Autowired
    private AiHealthReportMapper reportMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 验证 V34 已执行、表存在、report_date 唯一键与清理索引就绪。 */
    @Test
    void v34ShouldCreateTableWithUniqueKeyAndCleanupIndex() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version = '34' AND success = 1
                """, Integer.class);
        Integer tableCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'ai_health_reports'
                """, Integer.class);
        Integer uniqueKey = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'ai_health_reports'
                  AND index_name = 'uk_ai_health_reports_date'
                """, Integer.class);
        Integer cleanupIndex = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'ai_health_reports'
                  AND index_name = 'idx_ai_health_reports_created_at'
                """, Integer.class);

        assertEquals(1, migrationCount);
        assertEquals(1, tableCount);
        assertEquals(1, uniqueKey);
        assertEquals(1, cleanupIndex);
    }

    /** UPSERT：同日二次生成覆盖旧行而不产生重复行，读取回全部结构化列。 */
    @Test
    void upsertShouldOverwriteSameDateWithoutDuplicates() {
        // ODKU 返回值随驱动 useAffectedRows 语义而异（found-rows=1 / affected 下 update=2），
        // 故断言 >=1（真失败为 0），行数不变与内容覆盖由唯一键 + 读取断言保证。
        assertTrue(reportMapper.upsertReport(newEntity("succeeded", "first summary", null)) >= 1);
        assertTrue(reportMapper.upsertReport(newEntity("degraded", null, 50304)) >= 1);

        Integer rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_health_reports WHERE report_date = ?",
                Integer.class, java.sql.Date.valueOf(REPORT_DATE));
        assertEquals(1, rowCount);

        AiHealthReportEntity loaded = reportMapper.selectByDate(REPORT_DATE);
        assertNotNull(loaded.getId());
        assertEquals("degraded", loaded.getStatus());
        assertNull(loaded.getSummary());
        assertEquals(50304, loaded.getErrorCode());
        assertEquals("ai-health-report-v1", loaded.getPromptVersion());
    }

    /** selectById 读回 UPSERT 后的最新行。 */
    @Test
    void selectByIdShouldReturnLatestRow() {
        assertEquals(1, reportMapper.upsertReport(newEntity("succeeded", "kept", null)));
        Long id = reportMapper.selectByDate(REPORT_DATE).getId();
        assertEquals("kept", reportMapper.selectById(id).getSummary());
    }

    /** 聚合查询：软删服务器被排除、CASE 分级统计与 Top 服务器排序符合 MySQL 方言语义。 */
    @Test
    void aggregationsShouldExcludeSoftDeletedServersAndAggregateCorrectly() {
        jdbcTemplate.update("""
                INSERT INTO servers (id, name, host, ssh_host, ssh_user, ssh_auth_type, status,
                                     agent_status, deleted, delete_token)
                VALUES (?, 'live-server', '10.0.0.1', '10.0.0.1', 'root', 'password', 'online',
                        'online', 0, 'ACTIVE'),
                       (?, 'gone-server', '10.0.0.2', '10.0.0.2', 'root', 'password', 'online',
                        'online', 1, 'DELETED-1')
                """, TEST_SERVER_ID, TEST_SERVER_ID + 1);
        jdbcTemplate.update("""
                INSERT INTO servers (id, name, host, ssh_host, ssh_user, ssh_auth_type, status,
                                     agent_status, last_heartbeat_at, deleted, delete_token)
                VALUES (?, 'offline-server', '10.0.0.3', '10.0.0.3', 'root', 'password', 'offline',
                        'offline', '2026-09-10 20:30:40.123456', 0, 'ACTIVE')
                """, TEST_SERVER_ID + 2);
        jdbcTemplate.update("""
                INSERT INTO metrics (server_id, cpu_percent, memory_percent, disk_percent, collected_at)
                VALUES (?, 90.0, 40.0, 50.0, '2026-09-10 12:00:00'),
                       (?, 30.0, 60.0, 70.0, '2026-09-10 18:00:00')
                """, TEST_SERVER_ID, TEST_SERVER_ID + 1);
        jdbcTemplate.update("""
                INSERT INTO alert_records (rule_id, server_id, metric, current_value, threshold_value,
                                           level, status, triggered_at)
                VALUES (NULL, ?, 'cpu', 91.0, 80.0, 'critical', 'resolved', '2026-09-10 09:00:00'),
                       (NULL, ?, 'memory', 81.0, 80.0, 'warning', 'unread', '2026-09-10 10:00:00')
                """, TEST_SERVER_ID, TEST_SERVER_ID);

        try {
            LocalDateTime start = LocalDateTime.of(2026, 9, 10, 0, 0);
            LocalDateTime end = LocalDateTime.of(2026, 9, 11, 0, 0);

            ServerInventoryAggregate inventory = reportMapper.selectServerInventory();
            assertTrue(inventory.getTotalCount() >= 2);

            MetricAggregates metrics = reportMapper.selectMetricAggregates(start, end);
            // 软删服务器（gone-server）的采样被 JOIN deleted=0 排除：AVG/MAX CPU 取 live 的 90，
            // 磁盘同样不计入软删的 70%，MAX 取 live 的 50%。
            assertInstanceOf(Double.class, metrics.getAvgCpuPercent());
            assertEquals(90.0, metrics.getAvgCpuPercent(), 0.01);
            assertEquals(90.0, metrics.getMaxCpuPercent(), 0.01);
            assertEquals(40.0, metrics.getAvgMemoryPercent(), 0.01);
            assertEquals(40.0, metrics.getMaxMemoryPercent(), 0.01);
            assertEquals(50.0, metrics.getAvgDiskPercent(), 0.01);
            assertEquals(50.0, metrics.getMaxDiskPercent(), 0.01);
            assertEquals(TEST_SERVER_ID, reportMapper.selectMaxCpuServerId(start, end));

            AlertStatisticsAggregate alerts = reportMapper.selectAlertStatistics(start, end);
            assertEquals(2L, alerts.getTotalTriggered());
            assertEquals(1L, alerts.getCriticalCount());
            assertEquals(1L, alerts.getWarningCount());
            assertEquals(1L, alerts.getResolvedCount());

            List<TopAlertServerRow> topServers = reportMapper.selectTopAlertServers(start, end, 10);
            assertEquals(1, topServers.size());
            assertEquals(TEST_SERVER_ID, topServers.get(0).getServerId());
            assertEquals("live-server", topServers.get(0).getServerName());
            assertEquals(2L, topServers.get(0).getAlertCount());
            assertEquals(1L, topServers.get(0).getCriticalCount());

            OfflineServerRow offline = reportMapper.selectOfflineServers(50).stream()
                    .filter(row -> TEST_SERVER_ID + 2 == row.getServerId())
                    .findFirst().orElseThrow();
            assertEquals("offline-server", offline.getServerName());
            assertEquals("offline", offline.getAgentStatus());
            assertInstanceOf(LocalDateTime.class, offline.getLastHeartbeatAt());
            assertEquals(LocalDateTime.of(2026, 9, 10, 20, 30, 40, 123456000),
                    offline.getLastHeartbeatAt());
        } finally {
            jdbcTemplate.update("DELETE FROM alert_records WHERE server_id IN (?, ?)",
                    TEST_SERVER_ID, TEST_SERVER_ID);
            jdbcTemplate.update("DELETE FROM metrics WHERE server_id IN (?, ?, ?)",
                    TEST_SERVER_ID, TEST_SERVER_ID + 1, TEST_SERVER_ID + 2);
            jdbcTemplate.update("DELETE FROM servers WHERE id IN (?, ?, ?)",
                    TEST_SERVER_ID, TEST_SERVER_ID + 1, TEST_SERVER_ID + 2);
        }
    }

    /**
     * MyBatis 默认 returnInstanceForEmptyRow=false：空指标日的聚合 SQL 虽返回一行，
     * 但六个 AVG/MAX 映射列均为 NULL，因此 Mapper 返回 null，而非全 null 投影对象。
     * 服务层必须将该 null 安全转换为空指标事实；对应无 NPE 回归由 Service 单测覆盖。
     */
    @Test
    void emptyMetricDayShouldReturnNullForAllNullAggregateRow() {
        LocalDate emptyDay = LocalDate.of(2026, 9, 9);
        LocalDateTime start = emptyDay.atStartOfDay();
        LocalDateTime end = start.plusDays(1);
        Integer metricRows = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM metrics
                WHERE collected_at >= ? AND collected_at < ?
                """, Integer.class, start, end);
        assertEquals(0, metricRows);

        MetricAggregates metrics = reportMapper.selectMetricAggregates(start, end);

        assertNull(metrics);
        assertNull(reportMapper.selectMaxCpuServerId(start, end));
        assertNull(reportMapper.selectMaxMemoryServerId(start, end));
        assertNull(reportMapper.selectMaxDiskServerId(start, end));
    }

    /** 预算聚合：窗口内 total_tokens 求和，窗外行不计入。 */
    @Test
    void totalTokensAggregateShouldSumWithinWindow() {
        // 窗外行：created_at 显式置于窗口起点之前，不应计入求和
        // （newEntity 默认 created_at 恰落在本用例窗口内，需覆盖以构造真窗外样本）。
        AiHealthReportEntity outOfWindow = newEntity("succeeded", "a", null);
        outOfWindow.setTotalTokens(25);
        outOfWindow.setCreatedAt(REPORT_DATE.atStartOfDay());
        reportMapper.upsertReport(outOfWindow);

        // 窗内行：report_date 唯一键错开一天避开窗外行，created_at 落在窗口内。
        AiHealthReportEntity inWindow = newEntity("succeeded", "b", null);
        inWindow.setReportDate(REPORT_DATE.plusDays(1));
        inWindow.setTotalTokens(7);
        inWindow.setCreatedAt(REPORT_DATE.plusDays(1).atStartOfDay().plusHours(8));
        reportMapper.upsertReport(inWindow);

        LocalDateTime start = REPORT_DATE.plusDays(1).atStartOfDay();
        assertEquals(7L, reportMapper.sumTotalTokensBetween(start, start.plusDays(1)));
    }

    /** 过期清理只删除严格早于 cutoff 的行；批量大小限制单轮删除量。 */
    @Test
    void expiredBatchShouldDeleteOnlyEarlierRowsRespectingBatchSize() {
        LocalDateTime cutoff = LocalDateTime.of(2026, 9, 1, 0, 0, 0);
        AiHealthReportEntity older = newEntity("succeeded", "old", null);
        older.setCreatedAt(cutoff.minusDays(1));
        AiHealthReportEntity newer = newEntity("succeeded", "new", null);
        newer.setReportDate(REPORT_DATE.plusDays(1));
        newer.setCreatedAt(cutoff.plusDays(1));
        assertEquals(1, reportMapper.upsertReport(older));
        assertEquals(1, reportMapper.upsertReport(newer));

        assertEquals(1, reportMapper.deleteExpiredBatch(cutoff, 1));
        assertNull(reportMapper.selectByDate(older.getReportDate()));
        assertNotNull(reportMapper.selectByDate(newer.getReportDate()));
    }

    /** 清理由测试产生的行，避免残留。 */
    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM ai_health_reports WHERE report_date >= ?",
                java.sql.Date.valueOf(REPORT_DATE));
    }

    /** 构造一行指定状态的报告。 */
    private AiHealthReportEntity newEntity(String status, String summary, Integer errorCode) {
        AiHealthReportEntity entity = new AiHealthReportEntity();
        entity.setReportDate(REPORT_DATE);
        entity.setStatus(status);
        entity.setProvider("openai-compatible");
        entity.setModel("test-model");
        entity.setPromptVersion("ai-health-report-v1");
        entity.setSummary(summary);
        entity.setErrorCode(errorCode);
        entity.setResultJson("{}");
        entity.setDurationMs(100L);
        entity.setCreatedAt(LocalDateTime.of(2026, 9, 11, 7, 30));
        return entity;
    }

    /** 在 Spring 创建数据源前拒绝非本机或非隔离验证库。 */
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
            if (database == null || database.isBlank()
                    || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
