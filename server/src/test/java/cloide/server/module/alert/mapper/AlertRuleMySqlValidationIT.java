package cloide.server.module.alert.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import cloide.server.module.alert.entity.AlertStateEntity;
import cloide.server.module.alert.outbox.AlertResolvedEnvelopeFactory;
import cloide.server.module.alert.service.AlertEvaluationService;
import cloide.server.module.alert.service.AlertRuleService;
import cloide.server.module.metrics.outbox.OutboxService;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证 V13 告警规则唯一约束和软删除重建语义。
 *
 * <p>该测试直接验证 MySQL 的生成列、NULL 范围归一和唯一索引，H2 Mapper
 * 测试不承担这些方言相关行为的验证职责。</p>
 *
 * <p>后端审计 #17 的收口用例也在这里：行锁和锁定读只有 MySQL 能验证；规则服务走真实的
 * Spring 事务，H2 的生命周期用例没有事务。</p>
 */
@ActiveProfiles("test")
@SpringBootTest
@ContextConfiguration(initializers = AlertRuleMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AlertRuleMySqlValidationIT {

    /** 只用于本类的告警数据，不对应任何真实服务器。 */
    private static final long SERVER_ID = 900017L;

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AlertStateMapper stateMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private AlertRuleService ruleService;
    @Autowired
    private AlertEvaluationService evaluationService;

    /** 只替换 Outbox 登记：用例不往验证库留事件行，同时能断言恢复事件已登记。 */
    @MockitoBean
    private OutboxService outboxService;

    private long testCreatedBy;

    /** 验证 V13 已执行，通用规则查重、软删除后重建和指定服务器规则范围均符合预期。 */
    @Test
    void v13ShouldEnforceActiveRuleSignatureAndAllowRecreationAfterSoftDelete() {
        testCreatedBy = newCreatedBy();
        assertMigrationAndUniqueIndex();

        Long firstRuleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        assertNotNull(firstRuleId);
        assertEquals(0L, activeScopeId(firstRuleId));

        assertDuplicateInsertFails(null, "cpu", ">", new BigDecimal("80.00"), "warning");

        jdbcTemplate.update("UPDATE alert_rules SET deleted = 1, deleted_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now()), firstRuleId);
        assertNull(activeScopeId(firstRuleId));

        Long recreatedRuleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        assertNotNull(recreatedRuleId);
        assertEquals(0L, activeScopeId(recreatedRuleId));

        Long serverRuleId = insertRule(900001L, "cpu", ">", new BigDecimal("80.00"), "warning");
        assertNotNull(serverRuleId);
        assertEquals(900001L, activeScopeId(serverRuleId));
    }

    /** 后端审计 #17：真实事务下删除规则，未恢复的告警变为已恢复、状态行收口，并登记一次恢复事件。 */
    @Test
    void deletingRuleShouldResolveItsActiveAlert() {
        testCreatedBy = newCreatedBy();
        Long ruleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        long recordId = insertActiveAlert(ruleId);

        ruleService.deleteRule(ruleId);

        assertEquals(1, deletedFlag(ruleId));
        assertEquals(0, stateCount(ruleId));
        assertEquals("resolved", recordStatus(recordId));
        verify(outboxService).enqueue(eq(AlertResolvedEnvelopeFactory.EVENT_TYPE),
                eq(AlertResolvedEnvelopeFactory.ROUTING_KEY), any(), any());
    }

    /**
     * 后端审计 #17：对账关联规则表，只收口规则已停用的状态行，启用规则的不动。
     * 验证库里可能有别的用例留下的孤儿行，所以不断言收口总数。
     */
    @Test
    void reconcileShouldCloseOnlyStatesOfDisabledRules() {
        testCreatedBy = newCreatedBy();
        Long disabledRuleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        Long enabledRuleId = insertRule(null, "memory", ">=", new BigDecimal("90.00"), "warning");
        long disabledRecordId = insertActiveAlert(disabledRuleId);
        long enabledRecordId = insertActiveAlert(enabledRuleId);
        // 绕过接口停用，重放修复前的行为留下的孤儿行。
        jdbcTemplate.update("UPDATE alert_rules SET enabled = 0 WHERE id = ?", disabledRuleId);

        evaluationService.reconcileStatesOfInactiveRules(1000);

        assertEquals(0, stateCount(disabledRuleId));
        assertEquals("resolved", recordStatus(disabledRecordId));
        assertEquals(1, stateCount(enabledRuleId));
        assertEquals("unread", recordStatus(enabledRecordId));
        verify(outboxService, atLeastOnce()).enqueue(eq(AlertResolvedEnvelopeFactory.EVENT_TYPE),
                eq(AlertResolvedEnvelopeFactory.ROUTING_KEY), any(), any());
    }

    /**
     * 后端审计 #17：收口一方用锁定读取状态行。并发的评估写入（持续越界，version+1）被挡到收口事务结束，
     * 所以收口读到的版本一定还能删掉，不会把并发写入误报成乐观锁冲突。
     */
    @Test
    void lockingReadShouldHoldStateRowsAgainstConcurrentEvaluation() throws Exception {
        testCreatedBy = newCreatedBy();
        Long ruleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        long recordId = insertActiveAlert(ruleId);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            transactionTemplate.executeWithoutResult(status -> {
                List<AlertStateEntity> states = stateMapper.selectByRuleId(ruleId);
                assertEquals(1, states.size());
                Long stateId = states.get(0).getId();
                int version = states.get(0).getVersion();

                Future<Integer> concurrentBump = executor.submit(() -> withOneSecondLockWait(
                        () -> stateMapper.updateStateActive(stateId, recordId, LocalDateTime.now(), version)));
                ExecutionException blocked = assertThrows(ExecutionException.class,
                        () -> concurrentBump.get(10, TimeUnit.SECONDS));
                assertInstanceOf(CannotAcquireLockException.class, blocked.getCause());

                assertEquals(1, stateMapper.deleteState(stateId, version));
            });
        }
        assertEquals(0, stateCount(ruleId));
    }

    /**
     * 后端审计 #17：软删除与收口在同一事务。收口失败时规则保持未删除、告警原样保留、不登记恢复事件；
     * 阻塞解除后重试成功。
     */
    @Test
    void failedCloseShouldRollbackTheSoftDelete() throws Exception {
        testCreatedBy = newCreatedBy();
        Long ruleId = insertRule(null, "cpu", ">", new BigDecimal("80.00"), "warning");
        long recordId = insertActiveAlert(ruleId);
        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            // 另一个事务先锁住这条状态行不放，模拟并发评估正在写它。
            Future<?> blocker = executor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                stateMapper.selectByRuleId(ruleId);
                rowLocked.countDown();
                await(release);
            }));
            assertTrue(rowLocked.await(10, TimeUnit.SECONDS), "blocker did not lock the state row");
            try {
                assertThrows(CannotAcquireLockException.class, () -> transactionTemplate.executeWithoutResult(status -> {
                    jdbcTemplate.update("SET SESSION innodb_lock_wait_timeout = 1");
                    try {
                        ruleService.deleteRule(ruleId);
                    } finally {
                        jdbcTemplate.update("SET SESSION innodb_lock_wait_timeout = DEFAULT");
                    }
                }));
            } finally {
                release.countDown();
            }
            blocker.get(10, TimeUnit.SECONDS);

            assertEquals(0, deletedFlag(ruleId));
            assertEquals(1, stateCount(ruleId));
            assertEquals("unread", recordStatus(recordId));
            verify(outboxService, never()).enqueue(any(), any(), any(), any());

            ruleService.deleteRule(ruleId);
            assertEquals(1, deletedFlag(ruleId));
            assertEquals(0, stateCount(ruleId));
            assertEquals("resolved", recordStatus(recordId));
        }
    }

    /** 只清理当前测试通过唯一 created_by 标记创建的数据，绝不清空表或删除其他规则。 */
    @AfterEach
    void tearDown() {
        if (testCreatedBy != 0L) {
            jdbcTemplate.update("""
                    DELETE s FROM alert_states s JOIN alert_rules r ON r.id = s.rule_id
                    WHERE r.created_by = ?
                    """, testCreatedBy);
            jdbcTemplate.update("""
                    DELETE a FROM alert_records a JOIN alert_rules r ON r.id = a.rule_id
                    WHERE r.created_by = ?
                    """, testCreatedBy);
            jdbcTemplate.update("UPDATE alert_rules SET deleted = 1, deleted_at = ? WHERE created_by = ? AND deleted = 0",
                    Timestamp.valueOf(LocalDateTime.now()), testCreatedBy);
        }
    }

    /** 验证 Flyway V13 已成功执行且唯一索引存在。 */
    private void assertMigrationAndUniqueIndex() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version = '13' AND success = 1
                """, Integer.class);
        Integer uniqueIndexColumns = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'alert_rules'
                  AND index_name = 'uk_alert_rules_active_signature' AND non_unique = 0
                """, Integer.class);

        assertEquals(1, migrationCount);
        assertEquals(5, uniqueIndexColumns);
    }

    /** 插入带测试标记的规则并返回数据库生成的主键。 */
    private Long insertRule(Long serverId, String metric, String operator, BigDecimal thresholdValue, String level) {
        jdbcTemplate.update("""
                INSERT INTO alert_rules
                (server_id, metric, operator, threshold_value, level, enabled, deleted, created_by)
                VALUES (?, ?, ?, ?, ?, 1, 0, ?)
                """, serverId, metric, operator, thresholdValue, level, testCreatedBy);
        return jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /** 验证相同活跃五元组被 MySQL 唯一索引拒绝。 */
    private void assertDuplicateInsertFails(Long serverId, String metric, String operator,
            BigDecimal thresholdValue, String level) {
        try {
            insertRule(serverId, metric, operator, thresholdValue, level);
        } catch (org.springframework.dao.DuplicateKeyException exception) {
            return;
        }
        throw new AssertionError("active alert rule duplicate was not rejected");
    }

    /** 给规则造一条「已触发未恢复」的告警：一条 unread 记录加一条绑定它的活跃状态行，返回记录主键。 */
    private long insertActiveAlert(Long ruleId) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbcTemplate.update("""
                INSERT INTO alert_records
                (rule_id, server_id, metric, current_value, threshold_value, level, status, message, triggered_at)
                VALUES (?, ?, 'cpu', 95.00, 80.00, 'warning', 'unread', 'validation fixture', ?)
                """, ruleId, SERVER_ID, now);
        long recordId = jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbcTemplate.update("""
                INSERT INTO alert_states
                (rule_id, server_id, active, alert_record_id, first_triggered_at, last_triggered_at)
                VALUES (?, ?, 1, ?, ?, ?)
                """, ruleId, SERVER_ID, recordId, now, now);
        return recordId;
    }

    /** 查询规则的软删除标记。 */
    private int deletedFlag(Long ruleId) {
        return jdbcTemplate.queryForObject("SELECT deleted + 0 FROM alert_rules WHERE id = ?", Integer.class, ruleId);
    }

    /** 统计规则名下的状态行数。 */
    private int stateCount(Long ruleId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_states WHERE rule_id = ?", Integer.class, ruleId);
    }

    /** 查询告警记录的状态。 */
    private String recordStatus(long recordId) {
        return jdbcTemplate.queryForObject("SELECT status FROM alert_records WHERE id = ?", String.class, recordId);
    }

    /** 查询规则生成的活跃范围列，软删除记录必须为 NULL。 */
    private Long activeScopeId(Long ruleId) {
        return jdbcTemplate.queryForObject(
                "SELECT active_server_scope_id FROM alert_rules WHERE id = ?", Long.class, ruleId);
    }

    /** 生成本次测试专用的 created_by 标记。 */
    private static long newCreatedBy() {
        return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    }

    /**
     * 在独立事务里执行，并把这条连接的锁等待上限压到 1 秒，不必等默认的 50 秒。
     * 会话变量只影响借到的这条连接，用完还原，不带回连接池。
     */
    private <T> T withOneSecondLockWait(Supplier<T> work) {
        return transactionTemplate.execute(status -> {
            jdbcTemplate.update("SET SESSION innodb_lock_wait_timeout = 1");
            try {
                return work.get();
            } finally {
                jdbcTemplate.update("SET SESSION innodb_lock_wait_timeout = DEFAULT");
            }
        });
    }

    /** 等待放行信号，带本地截止时间。 */
    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "blocker was not released in time");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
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
