package cloide.server.module.alert.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.config.AppProperties;
import cloide.server.module.alert.entity.AlertNotificationEntity;
import cloide.server.module.alert.entity.AlertRecordEntity;
import cloide.server.module.alert.entity.AlertRuleEntity;
import cloide.server.module.alert.mapper.AlertNotificationMapper;
import cloide.server.module.alert.mapper.AlertRecordMapper;
import cloide.server.module.alert.vo.AlertRecordVo;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.client.RestTemplate;

/**
 * 告警通知重试状态机真实 SQL 回归（后端审计 U01/U02/U04）：用真实 Mapper XML 与 H2 验证
 * 重试成功回写并合并通知渠道、冻结 event_type 渲染触发/恢复文案、以及失败退避与抢占防重。
 */
class AlertNotificationStateMachineMybatisTests {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-08-05T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 5, 0, 0);

    private PooledDataSource dataSource;
    private SqlSession session;
    private AlertRecordMapper recordMapper;
    private AlertNotificationMapper notificationMapper;
    private RestTemplate restTemplate;
    private JavaMailSender mailSender;
    private AlertNotificationServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_notification_state_machine;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS alert_notifications");
            statement.execute("DROP TABLE IF EXISTS alert_records");
            statement.execute("""
                    CREATE TABLE alert_records (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        rule_id BIGINT,
                        server_id BIGINT NOT NULL,
                        metric VARCHAR(30) NOT NULL,
                        current_value DECIMAL(12, 2) NOT NULL,
                        threshold_value DECIMAL(12, 2) NOT NULL,
                        level VARCHAR(20) NOT NULL,
                        status VARCHAR(20) NOT NULL,
                        message VARCHAR(500) NOT NULL,
                        read_by BIGINT,
                        read_at TIMESTAMP,
                        triggered_at TIMESTAMP NOT NULL,
                        resolved_at TIMESTAMP,
                        notified_at TIMESTAMP,
                        notify_channels VARCHAR(100),
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            statement.execute("""
                    CREATE TABLE alert_notifications (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        alert_record_id BIGINT NOT NULL,
                        channel VARCHAR(20) NOT NULL,
                        event_type VARCHAR(20) NOT NULL DEFAULT 'triggered',
                        status VARCHAR(20) NOT NULL DEFAULT 'pending',
                        attempts INT NOT NULL DEFAULT 0,
                        next_attempt_at TIMESTAMP,
                        last_error VARCHAR(500),
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
        }
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(AlertRecordMapper.class);
        configuration.addMapper(AlertNotificationMapper.class);
        parseMapper(configuration, "mapper/alert/AlertRecordMapper.xml");
        parseMapper(configuration, "mapper/alert/AlertNotificationMapper.xml");
        session = new SqlSessionFactoryBuilder().build(configuration).openSession(true);
        recordMapper = session.getMapper(AlertRecordMapper.class);
        notificationMapper = session.getMapper(AlertNotificationMapper.class);
        restTemplate = mock(RestTemplate.class);
        mailSender = mock(JavaMailSender.class);
        service = newService(CLOCK);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    /** U01：首试失败后 retry() 送达成功，回写 notified_at 并按已有渠道合并 notify_channels。 */
    @Test
    void retryShouldWriteNotifiedAtAndMergeExistingChannels() {
        AlertRecordEntity record = insertRecord("unread");
        // 先有 email 渠道成功；后续 webhook 重试成功后应保留并追加 webhook，同时刷新通知时间。
        LocalDateTime earlier = LocalDateTime.of(2026, 8, 4, 23, 0);
        recordMapper.updateNotifiedInfo(record.getId(), earlier, "email");
        AlertRuleEntity rule = rule(null, null, "https://hooks.example.com/alert");
        AlertRecordVo recordVo = toVo(record);
        recordVo.setNotifyChannels(null);

        List<AlertNotificationEntity> rows = service.scheduleNotifications(rule, recordVo);
        when(restTemplate.postForObject(eq("https://hooks.example.com/alert"), any(), eq(String.class)))
                .thenThrow(new RuntimeException("webhook down"));
        service.sendScheduled(record.getId(), rows, rule, recordVo);

        AlertNotificationEntity failed = notificationMapper.selectByRecordId(record.getId()).get(0);
        assertEquals("pending", failed.getStatus());
        assertEquals(1, failed.getAttempts());
        assertNotNull(failed.getLastError());
        AlertRecordEntity afterFailure = recordMapper.selectRecordById(record.getId());
        assertEquals("email", afterFailure.getNotifyChannels());
        assertEquals(earlier, afterFailure.getNotifiedAt());

        // 时钟前进后重试成功：合并已有 email，并写入新的 notified_at。
        when(restTemplate.postForObject(eq("https://hooks.example.com/alert"), any(), eq(String.class)))
                .thenReturn("ok");
        Clock later = Clock.offset(CLOCK, java.time.Duration.ofSeconds(5));
        AlertNotificationServiceImpl retryService = newService(later);
        retryService.retry(failed, rule, recordVo);

        AlertRecordEntity afterRetry = recordMapper.selectRecordById(record.getId());
        assertNotNull(afterRetry.getNotifiedAt());
        assertEquals(NOW.plusSeconds(5), afterRetry.getNotifiedAt());
        assertEquals("email,webhook", afterRetry.getNotifyChannels());
        AlertNotificationEntity delivered = notificationMapper.selectByRecordId(record.getId()).get(0);
        assertEquals("sent", delivered.getStatus());
        assertEquals(2, delivered.getAttempts());
    }

    /** U01：sendScheduled() 同样合并记录已有渠道，不覆盖先送达的 email。 */
    @Test
    void sendScheduledShouldMergeExistingChannels() {
        AlertRecordEntity record = insertRecord("unread");
        recordMapper.updateNotifiedInfo(record.getId(), LocalDateTime.of(2026, 8, 4, 23, 0), "email");
        AlertRuleEntity rule = rule(null, null, "https://hooks.example.com/alert");
        AlertRecordVo recordVo = toVo(record);
        recordVo.setNotifyChannels("email");
        when(restTemplate.postForObject(eq("https://hooks.example.com/alert"), any(), eq(String.class)))
                .thenReturn("ok");

        List<AlertNotificationEntity> rows = service.scheduleNotifications(rule, recordVo);
        service.sendScheduled(record.getId(), rows, rule, recordVo);

        AlertRecordEntity loaded = recordMapper.selectRecordById(record.getId());
        assertEquals("email,webhook", loaded.getNotifyChannels());
        assertEquals(NOW, loaded.getNotifiedAt());
    }

    /** U02：触发通知在记录已 resolved 后重试，仍按冻结 event_type 发送 [告警] 文案。 */
    @Test
    void triggeredNotificationRetryAfterRecordResolvedStillRendersAlertCopy() {
        AlertRecordEntity record = insertRecord("unread");
        recordMapper.updateStatusToResolved(record.getId(), LocalDateTime.of(2026, 8, 4, 23, 30));
        AlertRuleEntity rule = rule("ops@example.com", null, null);
        AlertNotificationEntity notification = insertNotification(
                record.getId(), "email", "triggered", 1, NOW.minusSeconds(1));

        service.retry(notification, rule, toVo(recordMapper.selectRecordById(record.getId())));

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        String subject = captor.getValue().getSubject();
        String body = captor.getValue().getText();
        assertTrue(subject.startsWith("[告警] WARNING cpu"), subject);
        assertTrue(subject.contains("当前 92.3"), subject);
        assertTrue(body.contains("触发告警"), body);
        assertTrue(body.contains("当前值: 92.3"), body);
        assertFalse(body.contains("告警已恢复"), body);
    }

    /** U02：恢复通知重试仍按冻结 event_type 发送 [恢复] 文案，不因记录状态变化漂移。 */
    @Test
    void resolvedNotificationRetryStillRendersRecoveryCopy() {
        AlertRecordEntity record = insertRecord("unread");
        recordMapper.updateStatusToResolved(record.getId(), LocalDateTime.of(2026, 8, 4, 23, 30));
        AlertRuleEntity rule = rule("ops@example.com", null, null);
        AlertNotificationEntity notification = insertNotification(
                record.getId(), "email", "resolved", 1, NOW.minusSeconds(1));

        service.retry(notification, rule, toVo(recordMapper.selectRecordById(record.getId())));

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        String subject = captor.getValue().getSubject();
        String body = captor.getValue().getText();
        assertTrue(subject.startsWith("[恢复] WARNING cpu 已恢复"), subject);
        assertFalse(subject.contains("当前"), subject);
        assertTrue(body.contains("告警已恢复"), body);
        assertFalse(body.contains("当前值"), body);
    }

    /** U02：钉钉重试同样使用冻结的 triggered 语义，记录恢复后不发恢复卡片。 */
    @Test
    void triggeredDingtalkRetryAfterRecordResolvedStillUsesAlertText() {
        AlertRecordEntity record = insertRecord("unread");
        recordMapper.updateStatusToResolved(record.getId(), LocalDateTime.of(2026, 8, 4, 23, 30));
        AlertRuleEntity rule = rule(null, "https://dingtalk.example.com/robot", null);
        AlertNotificationEntity notification = insertNotification(
                record.getId(), "dingtalk", "triggered", 1, NOW.minusSeconds(1));

        service.retry(notification, rule, toVo(recordMapper.selectRecordById(record.getId())));

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate).postForObject(
                eq("https://dingtalk.example.com/robot"), captor.capture(), eq(String.class));
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) captor.getValue();
        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) payload.get("text");
        assertTrue(String.valueOf(text.get("content")).startsWith("【cloide-shell 告警】"));
    }

    /** U04：重试抢占成功后按新 attempts 回写退避；持旧 attempts 的迟到调用被抢占条件拒绝。 */
    @Test
    void staleRetryAfterFailedAttemptIsRejectedByClaimGuard() {
        AlertRecordEntity record = insertRecord("unread");
        AlertRuleEntity rule = rule(null, "https://dingtalk.example.com/robot", null);
        AlertNotificationEntity notification = insertNotification(
                record.getId(), "dingtalk", "triggered", 1, NOW.minusSeconds(1));
        when(restTemplate.postForObject(eq("https://dingtalk.example.com/robot"), any(), eq(String.class)))
                .thenThrow(new RuntimeException("dingtalk down"));

        service.retry(notification, rule, toVo(record));
        service.retry(notification, rule, toVo(record));

        verify(restTemplate, times(1)).postForObject(
                eq("https://dingtalk.example.com/robot"), any(), eq(String.class));
        AlertNotificationEntity failed = notificationMapper.selectByRecordId(record.getId()).get(0);
        assertEquals("pending", failed.getStatus());
        assertEquals(2, failed.getAttempts());
        assertEquals(NOW.plusSeconds(4), failed.getNextAttemptAt());
        assertEquals("RuntimeException: dingtalk down", failed.getLastError());
    }

    private AlertNotificationServiceImpl newService(Clock clock) {
        AppProperties appProperties = new AppProperties();
        appProperties.getAlert().setNotificationEnabled(true);
        return new AlertNotificationServiceImpl(appProperties, recordMapper, notificationMapper,
                restTemplate, Optional.of(mailSender), clock);
    }

    private AlertRecordEntity insertRecord(String status) {
        AlertRecordEntity record = new AlertRecordEntity();
        record.setRuleId(10L);
        record.setServerId(7L);
        record.setMetric("cpu");
        record.setCurrentValue(new BigDecimal("92.30"));
        record.setThresholdValue(new BigDecimal("80"));
        record.setLevel("warning");
        record.setStatus(status);
        record.setMessage("cpu high");
        record.setTriggeredAt(LocalDateTime.of(2026, 8, 4, 23, 0));
        recordMapper.insertRecord(record);
        return recordMapper.selectRecordById(record.getId());
    }

    private AlertNotificationEntity insertNotification(Long recordId, String channel, String eventType,
            int attempts, LocalDateTime nextAttemptAt) {
        AlertNotificationEntity entity = new AlertNotificationEntity();
        entity.setAlertRecordId(recordId);
        entity.setChannel(channel);
        entity.setEventType(eventType);
        entity.setStatus("pending");
        entity.setAttempts(attempts);
        entity.setNextAttemptAt(nextAttemptAt);
        notificationMapper.insert(entity);
        return entity;
    }

    private AlertRecordVo toVo(AlertRecordEntity entity) {
        AlertRecordVo vo = new AlertRecordVo();
        vo.setId(entity.getId());
        vo.setRuleId(entity.getRuleId());
        vo.setServerId(entity.getServerId());
        vo.setMetric(entity.getMetric());
        vo.setCurrentValue(entity.getCurrentValue());
        vo.setThresholdValue(entity.getThresholdValue());
        vo.setLevel(entity.getLevel());
        vo.setStatus(entity.getStatus());
        vo.setMessage(entity.getMessage());
        vo.setTriggeredAt(AlertRecordVo.toOffset(entity.getTriggeredAt()));
        vo.setResolvedAt(AlertRecordVo.toOffset(entity.getResolvedAt()));
        vo.setNotifiedAt(AlertRecordVo.toOffset(entity.getNotifiedAt()));
        vo.setNotifyChannels(entity.getNotifyChannels());
        return vo;
    }

    private static AlertRuleEntity rule(String email, String dingtalk, String webhook) {
        AlertRuleEntity rule = new AlertRuleEntity();
        rule.setId(10L);
        rule.setLevel("warning");
        rule.setMetric("cpu");
        rule.setThresholdValue(new BigDecimal("80"));
        rule.setNotifyEmail(email);
        rule.setNotifyDingtalk(dingtalk);
        rule.setNotifyWebhook(webhook);
        return rule;
    }

    private static void parseMapper(Configuration configuration, String resource) throws Exception {
        try (var mapperXml = Resources.getResourceAsReader(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
    }
}
