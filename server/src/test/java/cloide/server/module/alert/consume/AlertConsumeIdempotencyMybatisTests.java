package cloide.server.module.alert.consume;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import cloide.server.config.AppProperties;
import cloide.server.module.alert.entity.AlertNotificationEntity;
import cloide.server.module.alert.entity.AlertRecordEntity;
import cloide.server.module.alert.entity.AlertRuleEntity;
import cloide.server.module.alert.mapper.AlertRecordMapper;
import cloide.server.module.alert.mapper.AlertRuleMapper;
import cloide.server.module.alert.notification.AlertNotificationService;
import cloide.server.module.ai.outbox.AiAlertExplanationEnvelopeFactory;
import cloide.server.module.metrics.outbox.OutboxService;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 消费幂等原子认领真实 SQL 回归（后端审计 U03）：真实 Spring 事务 + MyBatis Mapper 代理 +
 * H2，验证并发同 eventId 只有赢家排程、failed -> consumed 重放原子接管，以及业务异常回滚认领。
 */
class AlertConsumeIdempotencyMybatisTests {

    private static final String EVENT_ID = "ce4cb5a4-ff5c-4514-a7b9-1ab5cc7e81b0";
    private static final long RECORD_ID = 789L;
    private static final long RULE_ID = 456L;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-08-05T00:00:00Z"), ZoneOffset.UTC);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private PooledDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;
    private ConsumeRecordMapper realConsumeRecordMapper;
    private TransactionTemplate transactionTemplate;
    private AlertNotificationService notificationService;
    private AlertRuleMapper ruleMapper;
    private AlertRecordMapper recordMapper;
    private AlertTriggeredConsumer consumer;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_consume_idempotency;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS message_consume_records");
            statement.execute("""
                    CREATE TABLE message_consume_records (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        consumer VARCHAR(64) NOT NULL,
                        event_id VARCHAR(36) NOT NULL,
                        status VARCHAR(20) NOT NULL DEFAULT 'consumed',
                        attempts INT NOT NULL DEFAULT 0,
                        last_error VARCHAR(500),
                        consumed_at TIMESTAMP,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        UNIQUE KEY uk_consume_event (consumer, event_id)
                    )
                    """);
        }
        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setMapperLocations(new PathMatchingResourcePatternResolver()
                .getResources("classpath:mapper/alert/ConsumeRecordMapper.xml"));
        factoryBean.afterPropertiesSet();
        sqlSessionFactory = factoryBean.getObject();
        realConsumeRecordMapper = new SqlSessionTemplate(sqlSessionFactory)
                .getMapper(ConsumeRecordMapper.class);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        notificationService = mock(AlertNotificationService.class);
        ruleMapper = mock(AlertRuleMapper.class);
        recordMapper = mock(AlertRecordMapper.class);
        ObjectProvider<AiAlertExplanationEnvelopeFactory> explanationProvider = mock(ObjectProvider.class);
        consumer = new AlertTriggeredConsumer(objectMapper, notificationService, ruleMapper, recordMapper,
                realConsumeRecordMapper, transactionTemplate, CLOCK, new AlertTriggeredMessageValidator(),
                new AppProperties(), mock(OutboxService.class), explanationProvider);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    /** 并发同 eventId：先到赢家持锁排程，后到线程撞唯一键并接管失败返回 0，只有一次排程。 */
    @Test
    void concurrentConsumeShouldHaveExactlyOneSchedulingWinner() throws Exception {
        stubRuleAndRecord();
        CountDownLatch winnerEnteredSchedule = new CountDownLatch(1);
        CountDownLatch releaseWinner = new CountDownLatch(1);
        when(notificationService.scheduleNotifications(any(), any())).thenAnswer(invocation -> {
            winnerEnteredSchedule.countDown();
            assertTrue(releaseWinner.await(5, TimeUnit.SECONDS));
            return List.<AlertNotificationEntity>of();
        });
        CountDownLatch secondInsertAttempted = new CountDownLatch(1);
        AtomicInteger insertCalls = new AtomicInteger();
        ConsumeRecordMapper countingMapper = new DelegatingConsumeRecordMapper(realConsumeRecordMapper) {
            @Override
            public int insertConsumed(ConsumeRecordEntity record) {
                if (insertCalls.incrementAndGet() == 2) {
                    secondInsertAttempted.countDown();
                }
                return super.insertConsumed(record);
            }
        };
        AlertTriggeredConsumer concurrentConsumer = newConsumer(countingMapper);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> winner = executor.submit(() -> concurrentConsumer.onMessage(envelopeMessage(EVENT_ID)));
            assertTrue(winnerEnteredSchedule.await(5, TimeUnit.SECONDS));
            Future<?> loser = executor.submit(() -> concurrentConsumer.onMessage(envelopeMessage(EVENT_ID)));
            assertTrue(secondInsertAttempted.await(5, TimeUnit.SECONDS));
            releaseWinner.countDown();
            winner.get(5, TimeUnit.SECONDS);
            loser.get(5, TimeUnit.SECONDS);
        } finally {
            releaseWinner.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }

        verify(notificationService, times(1)).scheduleNotifications(any(), any());
        verify(notificationService, never()).sendScheduled(any(), any(), any(), any());
        assertEquals(1, countConsumeRows());
        assertEquals("consumed", consumeStatus(EVENT_ID));
    }

    /** failed -> consumed 重放：撞唯一键后原子接管成功，继续排程并恢复 consumed 行。 */
    @Test
    void failedReplayShouldTakeOverClaimAtomically() throws Exception {
        stubRuleAndRecord();
        realConsumeRecordMapper.upsertFailed(AlertTriggeredConsumer.CONSUMER_NAME, EVENT_ID, 3, "previous failure");
        doReturn(List.of()).when(notificationService).scheduleNotifications(any(), any());

        consumer.onMessage(envelopeMessage(EVENT_ID));

        verify(notificationService, times(1)).scheduleNotifications(any(), any());
        assertEquals("consumed", consumeStatus(EVENT_ID));
        assertEquals(0, consumeAttempts(EVENT_ID));
        assertNull(consumeLastError(EVENT_ID));
        assertTrue(consumeRowConsumedAt(EVENT_ID) != null);
    }

    /** 认领后业务异常：整事务回滚幂等认领，允许同一 eventId 重试并成功。 */
    @Test
    void businessFailureShouldRollbackClaimAndAllowRetry() throws Exception {
        stubRuleAndRecord();
        when(notificationService.scheduleNotifications(any(), any()))
                .thenThrow(new RuntimeException("db unavailable"));

        assertThrows(RuntimeException.class, () -> consumer.onMessage(envelopeMessage(EVENT_ID)));
        assertEquals(0, countConsumeRows());

        doReturn(List.of()).when(notificationService).scheduleNotifications(any(), any());
        consumer.onMessage(envelopeMessage(EVENT_ID));

        verify(notificationService, times(2)).scheduleNotifications(any(), any());
        assertEquals(1, countConsumeRows());
        assertEquals("consumed", consumeStatus(EVENT_ID));
    }

    private AlertTriggeredConsumer newConsumer(ConsumeRecordMapper consumeRecordMapper) {
        return new AlertTriggeredConsumer(objectMapper, notificationService, ruleMapper, recordMapper,
                consumeRecordMapper, transactionTemplate, CLOCK, new AlertTriggeredMessageValidator(),
                new AppProperties(), mock(OutboxService.class), mock(ObjectProvider.class));
    }

    private void stubRuleAndRecord() {
        AlertRuleEntity rule = new AlertRuleEntity();
        rule.setId(RULE_ID);
        rule.setEnabled(true);
        rule.setNotifyDingtalk("https://dingtalk.example.com/robot");
        when(ruleMapper.selectActiveRuleById(RULE_ID)).thenReturn(rule);
        AlertRecordEntity record = new AlertRecordEntity();
        record.setId(RECORD_ID);
        record.setRuleId(RULE_ID);
        record.setServerId(1L);
        record.setMetric("cpu");
        record.setTriggeredAt(LocalDateTime.of(2026, 8, 5, 0, 0));
        when(recordMapper.selectRecordById(RECORD_ID)).thenReturn(record);
    }

    private Message envelopeMessage(String eventId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", 1L);
        payload.put("rule_id", RULE_ID);
        payload.put("record_id", RECORD_ID);
        payload.put("metric", "cpu");
        payload.put("current_value", 92.5);
        payload.put("threshold_value", 80.0);
        payload.put("level", "warning");
        payload.put("status", "unread");
        payload.put("triggered_at", "2026-08-05T00:00:00Z");
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event_id", eventId);
        envelope.put("event_type", "alert.triggered");
        envelope.put("schema_version", 1);
        envelope.put("occurred_at", "2026-08-05T00:00:00Z");
        envelope.put("producer", "alert-service");
        envelope.put("payload", payload);
        try {
            return new Message(objectMapper.writeValueAsBytes(envelope), new MessageProperties());
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private int countConsumeRows() throws Exception {
        return queryInt("SELECT COUNT(*) FROM message_consume_records WHERE event_id = '" + EVENT_ID + "'");
    }

    private String consumeStatus(String eventId) throws Exception {
        return queryString("SELECT status FROM message_consume_records WHERE event_id = '" + eventId + "'");
    }

    private int consumeAttempts(String eventId) throws Exception {
        return queryInt("SELECT attempts FROM message_consume_records WHERE event_id = '" + eventId + "'");
    }

    private String consumeLastError(String eventId) throws Exception {
        return queryString("SELECT last_error FROM message_consume_records WHERE event_id = '" + eventId + "'");
    }

    private LocalDateTime consumeRowConsumedAt(String eventId) throws Exception {
        try (Connection connection = dataSource.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT consumed_at FROM message_consume_records WHERE event_id = ?")) {
            statement.setString(1, eventId);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getObject(1, LocalDateTime.class);
            }
        }
    }

    private int queryInt(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private String queryString(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getString(1);
        }
    }

    /** 委托真实 Mapper 代理，仅用于在并发用例里观测第二次 insert 到达（SQL 仍走真实层）。 */
    private static class DelegatingConsumeRecordMapper implements ConsumeRecordMapper {
        private final ConsumeRecordMapper delegate;

        DelegatingConsumeRecordMapper(ConsumeRecordMapper delegate) {
            this.delegate = delegate;
        }

        @Override
        public int upsertConsumed(ConsumeRecordEntity record) {
            return delegate.upsertConsumed(record);
        }

        @Override
        public int insertConsumed(ConsumeRecordEntity record) {
            return delegate.insertConsumed(record);
        }

        @Override
        public int claimFailedAsConsumed(String consumer, String eventId, LocalDateTime consumedAt) {
            return delegate.claimFailedAsConsumed(consumer, eventId, consumedAt);
        }

        @Override
        public boolean existsConsumed(String consumer, String eventId) {
            return delegate.existsConsumed(consumer, eventId);
        }

        @Override
        public int upsertFailed(String consumer, String eventId, int attempts, String lastError) {
            return delegate.upsertFailed(consumer, eventId, attempts, lastError);
        }

        @Override
        public List<Map<String, Object>> countByConsumerAndStatus(String status, LocalDateTime since) {
            return delegate.countByConsumerAndStatus(status, since);
        }
    }
}
