package cloide.server.module.alert.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.module.alert.consume.ConsumeRecordEntity;
import cloide.server.module.alert.consume.ConsumeRecordMapper;
import cloide.server.module.alert.consume.ConsumeStatus;
import cloide.server.module.alert.entity.AlertNotificationEntity;
import cloide.server.module.alert.mapper.AlertNotificationMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 配置下验证 V109 event_type 列、通知原子抢占 SQL 与
 * ConsumeRecordMapper 原子认领在 MySQL 8.4 上可执行。
 */
@ActiveProfiles("test")
@SpringBootTest
@ContextConfiguration(initializers = AlertNotificationMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AlertNotificationMySqlValidationIT {

    private static final long VALIDATION_RECORD_ID = 910001L;

    /** 阻止真实 MySQL 验收误连开发库；只有显式启用且目标为本机隔离库时才允许加载测试上下文。 */
    private static void validateTargetDatabase() {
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

    /** 在 Spring 创建数据源之前校验真实 MySQL 验收目标，避免不安全配置触发数据库连接。 */
    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
            validateTargetDatabase();
        }
    }

    @Autowired
    private AlertNotificationMapper notificationMapper;

    @Autowired
    private ConsumeRecordMapper consumeRecordMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 验证 V109 列定义、默认值 triggered，以及 Mapper 对 resolved 的读写与重试查询映射。 */
    @Test
    void eventTypeColumnShouldMatchV109AndRoundTripThroughMapper() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '109' AND success = 1",
                Integer.class));
        Map<String, Object> column = jdbcTemplate.queryForMap(
                "SELECT COLUMN_TYPE AS column_type, IS_NULLABLE AS is_nullable, COLUMN_DEFAULT AS column_default "
                        + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'alert_notifications' AND COLUMN_NAME = 'event_type'");
        assertNotNull(column);
        assertTrue(String.valueOf(column.get("column_type")).toLowerCase().startsWith("varchar(20)"),
                String.valueOf(column));
        assertEquals("NO", column.get("is_nullable"));
        String defaultValue = column.get("column_default") == null
                ? null : String.valueOf(column.get("column_default")).replace("'", "");
        assertEquals("triggered", defaultValue);

        deleteValidationNotifications();
        try {
            LocalDateTime due = LocalDateTime.of(2026, 8, 5, 12, 0);
            jdbcTemplate.update("""
                    INSERT INTO alert_notifications
                      (alert_record_id, channel, status, attempts, next_attempt_at, last_error)
                    VALUES (?, 'email', 'pending', 0, ?, NULL)
                    """, VALIDATION_RECORD_ID, due);
            List<AlertNotificationEntity> defaults = notificationMapper.selectByRecordId(VALIDATION_RECORD_ID);
            assertEquals(1, defaults.size());
            assertEquals("triggered", defaults.get(0).getEventType());

            AlertNotificationEntity resolved = new AlertNotificationEntity();
            resolved.setAlertRecordId(VALIDATION_RECORD_ID);
            resolved.setChannel("dingtalk");
            resolved.setEventType("resolved");
            resolved.setStatus("pending");
            resolved.setAttempts(0);
            resolved.setNextAttemptAt(due);
            assertEquals(1, notificationMapper.insert(resolved));
            assertNotNull(resolved.getId());

            List<AlertNotificationEntity> rows = notificationMapper.selectByRecordId(VALIDATION_RECORD_ID);
            assertEquals(2, rows.size());
            assertEquals("resolved", rows.get(1).getEventType());
            assertTrue(notificationMapper.selectPendingForRetry(due.plusSeconds(1), 10000).stream()
                    .anyMatch(row -> resolved.getId().equals(row.getId())
                            && "resolved".equals(row.getEventType())));
        } finally {
            deleteValidationNotifications();
        }
    }

    /** 验证首试/重试原子抢占与 markAttempt 状态守卫在 MySQL 8.4 上按条件生效。 */
    @Test
    void atomicClaimAndMarkAttemptShouldEnforceStateGuards() {
        deleteValidationNotifications();
        try {
            LocalDateTime now = LocalDateTime.of(2026, 8, 5, 12, 0);
            LocalDateTime lease = now.plusSeconds(60);
            AlertNotificationEntity first = newNotification("email", "triggered", 0, now.minusSeconds(1));
            assertEquals(1, notificationMapper.insert(first));

            assertEquals(1, notificationMapper.claimFirstAttempt(first.getId(), lease));
            assertEquals(0, notificationMapper.claimFirstAttempt(first.getId(), lease));
            AlertNotificationEntity claimedFirst = notificationMapper.selectByRecordId(VALIDATION_RECORD_ID).get(0);
            assertEquals(1, claimedFirst.getAttempts());
            assertEquals(lease, claimedFirst.getNextAttemptAt());

            assertEquals(1, notificationMapper.markAttempt(first.getId(), "sent", 1, null, null));
            assertEquals(0, notificationMapper.markAttempt(first.getId(), "pending", 2, lease, "late failure"));
            assertEquals(0, notificationMapper.markAttempt(first.getId(), "failed", 2, null, "late failure"));
            AlertNotificationEntity sent = notificationMapper.selectByRecordId(VALIDATION_RECORD_ID).get(0);
            assertEquals("sent", sent.getStatus());
            assertEquals(1, sent.getAttempts());
            assertNull(sent.getLastError());

            AlertNotificationEntity retry = newNotification("dingtalk", "triggered", 1, now.minusSeconds(1));
            assertEquals(1, notificationMapper.insert(retry));
            assertEquals(0, notificationMapper.claimForRetry(retry.getId(), 0, now, lease));
            assertEquals(1, notificationMapper.claimForRetry(retry.getId(), 1, now, lease));
            assertEquals(0, notificationMapper.claimForRetry(retry.getId(), 1, now, lease));
            AlertNotificationEntity claimedRetry = notificationMapper.selectByRecordId(VALIDATION_RECORD_ID).stream()
                    .filter(row -> retry.getId().equals(row.getId()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(2, claimedRetry.getAttempts());
            assertEquals(lease, claimedRetry.getNextAttemptAt());
        } finally {
            deleteValidationNotifications();
        }
    }

    /** 验证 ConsumeRecordMapper 纯 INSERT 认领、重复键翻译与 failed -> consumed 原子接管。 */
    @Test
    void consumeRecordMapperShouldAtomicallyClaimAndTakeOverFailedRows() {
        String consumer = "alert-notifier";
        String freshEventId = UUID.randomUUID().toString();
        String failedEventId = UUID.randomUUID().toString();
        LocalDateTime consumedAt = LocalDateTime.of(2026, 8, 5, 12, 0);
        try {
            ConsumeRecordEntity fresh = new ConsumeRecordEntity();
            fresh.setConsumer(consumer);
            fresh.setEventId(freshEventId);
            fresh.setStatus(ConsumeStatus.CONSUMED.ruleValue());
            fresh.setAttempts(0);
            fresh.setConsumedAt(consumedAt);
            assertEquals(1, consumeRecordMapper.insertConsumed(fresh));
            assertNotNull(fresh.getId());
            assertTrue(consumeRecordMapper.existsConsumed(consumer, freshEventId));
            assertThrows(DuplicateKeyException.class, () -> consumeRecordMapper.insertConsumed(fresh));
            assertEquals(0, consumeRecordMapper.claimFailedAsConsumed(consumer, freshEventId, consumedAt));

            assertEquals(1, consumeRecordMapper.upsertFailed(consumer, failedEventId, 3, "previous failure"));
            assertFalse(consumeRecordMapper.existsConsumed(consumer, failedEventId));
            assertEquals(1, consumeRecordMapper.claimFailedAsConsumed(consumer, failedEventId, consumedAt));
            assertTrue(consumeRecordMapper.existsConsumed(consumer, failedEventId));
            assertEquals(0, consumeRecordMapper.claimFailedAsConsumed(consumer, failedEventId, consumedAt));
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT status, attempts, last_error, consumed_at FROM message_consume_records "
                            + "WHERE consumer = ? AND event_id = ?", consumer, failedEventId);
            assertEquals("consumed", row.get("status"));
            assertEquals(0, ((Number) row.get("attempts")).intValue());
            assertNull(row.get("last_error"));
            assertNotNull(row.get("consumed_at"));
        } finally {
            jdbcTemplate.update("DELETE FROM message_consume_records WHERE consumer = ? AND event_id IN (?, ?)",
                    consumer, freshEventId, failedEventId);
        }
    }

    private AlertNotificationEntity newNotification(String channel, String eventType, int attempts,
            LocalDateTime nextAttemptAt) {
        AlertNotificationEntity entity = new AlertNotificationEntity();
        entity.setAlertRecordId(VALIDATION_RECORD_ID);
        entity.setChannel(channel);
        entity.setEventType(eventType);
        entity.setStatus("pending");
        entity.setAttempts(attempts);
        entity.setNextAttemptAt(nextAttemptAt);
        return entity;
    }

    private void deleteValidationNotifications() {
        jdbcTemplate.update("DELETE FROM alert_notifications WHERE alert_record_id = ?", VALIDATION_RECORD_ID);
    }
}
