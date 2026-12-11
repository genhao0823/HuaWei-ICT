package cloide.server.module.alert.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import cloide.server.module.alert.entity.AlertRuleEntity;
import cloide.server.module.alert.outbox.AlertResolvedEnvelopeFactory;
import cloide.server.module.alert.outbox.AlertTriggeredEnvelopeFactory;
import cloide.server.module.alert.service.AlertEvaluationServiceImpl;
import cloide.server.module.alert.service.AlertStateMachine;
import cloide.server.module.metrics.outbox.OutboxService;
import cloide.server.module.metrics.vo.MetricsLatestVo;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 告警记录与状态行的生命周期回归（后端审计 #02）。用真实 Mapper XML 加 H2 重放卡片里的
 * 真机步骤：活跃告警的记录超过保留期不被清理；恢复后状态行收口，再次越界能重新触发；
 * 记录已经被删掉时，恢复同样要收口状态行。
 */
@ExtendWith(MockitoExtension.class)
class AlertRecordLifecycleMybatisTests {

    private static final long SERVER_ID = 1L;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-22T00:00:00Z"), ZoneOffset.UTC);
    /** 晚于所有记录的触发时间，传给清理即等同“全部超过保留期”。 */
    private static final LocalDateTime AFTER_EVERYTHING = LocalDateTime.of(2026, 8, 1, 0, 0);

    // 规则查询和事件出口不是本用例的对象，用替身；记录、状态、清理都走真实 SQL 和真实状态机。
    @Mock
    private AlertRuleMapper ruleMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private OutboxService outboxService;
    @Mock
    private AlertTriggeredEnvelopeFactory triggeredEnvelopeFactory;
    @Mock
    private AlertResolvedEnvelopeFactory resolvedEnvelopeFactory;

    private PooledDataSource dataSource;
    private SqlSession session;
    private AlertRecordCleanupMapper cleanupMapper;
    private AlertEvaluationServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_record_lifecycle;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS alert_states");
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
                    CREATE TABLE alert_states (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        rule_id BIGINT NOT NULL,
                        server_id BIGINT NOT NULL,
                        active BOOLEAN NOT NULL,
                        breach_count INT NOT NULL DEFAULT 0,
                        alert_record_id BIGINT,
                        first_triggered_at TIMESTAMP,
                        last_triggered_at TIMESTAMP,
                        resolved_at TIMESTAMP,
                        version INT NOT NULL,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
        }
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(AlertRecordMapper.class);
        configuration.addMapper(AlertStateMapper.class);
        configuration.addMapper(AlertRecordCleanupMapper.class);
        parseMapper(configuration, "mapper/alert/AlertRecordMapper.xml");
        parseMapper(configuration, "mapper/alert/AlertStateMapper.xml");
        parseMapper(configuration, "mapper/alert/AlertRecordCleanupMapper.xml");
        session = new SqlSessionFactoryBuilder().build(configuration).openSession(true);
        cleanupMapper = session.getMapper(AlertRecordCleanupMapper.class);
        service = new AlertEvaluationServiceImpl(ruleMapper, session.getMapper(AlertStateMapper.class),
                session.getMapper(AlertRecordMapper.class), new AlertStateMachine(), eventPublisher, outboxService,
                triggeredEnvelopeFactory, resolvedEnvelopeFactory, CLOCK);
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

    /** 活跃告警的记录不会被保留期清理删掉，所以恢复后能收口，再次越界也能重新触发。 */
    @Test
    void activeAlertSurvivesCleanupAndCanTriggerAgain() throws Exception {
        when(ruleMapper.selectEnabledRulesForServer(SERVER_ID)).thenReturn(List.of(cpuAboveEighty()));
        service.evaluate(metrics("90"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'unread'"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));

        assertEquals(0, cleanupMapper.deleteExpiredBatch(AFTER_EVERYTHING, 100));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_records"));

        service.evaluate(metrics("20"));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_states"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'resolved'"));

        service.evaluate(metrics("95"));
        assertEquals(2, count("SELECT COUNT(*) FROM alert_records"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));
    }

    /** 记录已被删掉（升级前清理造成的损坏）：恢复时状态行仍要收口，且不发恢复事件。 */
    @Test
    void recoveryDropsStateWhoseRecordWasAlreadyRemoved() throws Exception {
        when(ruleMapper.selectEnabledRulesForServer(SERVER_ID)).thenReturn(List.of(cpuAboveEighty()));
        service.evaluate(metrics("90"));
        clearInvocations(eventPublisher, outboxService);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM alert_records");
        }

        service.evaluate(metrics("20"));

        assertEquals(0, count("SELECT COUNT(*) FROM alert_states"));
        verifyNoMoreInteractions(eventPublisher, outboxService);
    }

    private int count(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }

    private static MetricsLatestVo metrics(String cpu) {
        MetricsLatestVo vo = new MetricsLatestVo();
        vo.setServerId(SERVER_ID);
        vo.setCpuPercent(new BigDecimal(cpu));
        return vo;
    }

    private static AlertRuleEntity cpuAboveEighty() {
        AlertRuleEntity rule = new AlertRuleEntity();
        rule.setId(1L);
        rule.setMetric("cpu");
        rule.setOperator(">");
        rule.setThresholdValue(new BigDecimal("80"));
        rule.setLevel("warning");
        return rule;
    }

    private static void parseMapper(Configuration configuration, String resource) throws Exception {
        try (var mapperXml = Resources.getResourceAsReader(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
    }
}
