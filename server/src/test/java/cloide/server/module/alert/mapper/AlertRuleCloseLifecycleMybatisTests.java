package cloide.server.module.alert.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import cloide.server.module.alert.dto.CreateAlertRuleRequest;
import cloide.server.module.alert.dto.UpdateAlertRuleRequest;
import cloide.server.module.alert.outbox.AlertResolvedEnvelopeFactory;
import cloide.server.module.alert.outbox.AlertTriggeredEnvelopeFactory;
import cloide.server.module.alert.service.AlertEvaluationService;
import cloide.server.module.alert.service.AlertEvaluationServiceImpl;
import cloide.server.module.alert.service.AlertResolvedEvent;
import cloide.server.module.alert.service.AlertRuleService;
import cloide.server.module.alert.service.AlertRuleServiceImpl;
import cloide.server.module.alert.service.AlertStateMachine;
import cloide.server.module.alert.vo.AlertRuleVo;
import cloide.server.module.metrics.outbox.OutboxService;
import cloide.server.module.metrics.vo.MetricsLatestVo;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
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
 * 规则删除、停用与对账的告警生命周期回归（后端审计 #17）。规则、状态、记录三张表都走真实
 * Mapper XML 和真实 SQL（H2），规则服务和评估器是真实对象，重放卡片里的步骤：告警触发后
 * 删除或停用规则，记录要变为已恢复、状态行要收口；规则被绕过接口改掉后留下的孤儿由对账收口。
 *
 * <p>事件出口和 Outbox 不是本用例的对象，用替身。这里没有 Spring 事务，「同一事务提交」
 * 由两个方法上的 {@code @Transactional} 保证，不在本用例的验证范围内。</p>
 */
@ExtendWith(MockitoExtension.class)
class AlertRuleCloseLifecycleMybatisTests {

    private static final long SERVER_ID = 1L;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-22T00:00:00Z"), ZoneOffset.UTC);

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
    private AlertRuleMapper ruleMapper;
    private AlertRuleService ruleService;
    private AlertEvaluationService evaluationService;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_rule_close_lifecycle;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS alert_states");
            statement.execute("DROP TABLE IF EXISTS alert_records");
            statement.execute("DROP TABLE IF EXISTS alert_rules");
            statement.execute("""
                    CREATE TABLE alert_rules (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        server_id BIGINT,
                        metric VARCHAR(30) NOT NULL,
                        operator VARCHAR(5) NOT NULL,
                        threshold_value DECIMAL(12, 2) NOT NULL,
                        level VARCHAR(20) NOT NULL,
                        confirm_count INT NOT NULL DEFAULT 1,
                        notify_email VARCHAR(500),
                        notify_dingtalk VARCHAR(500),
                        notify_webhook VARCHAR(500),
                        enabled BOOLEAN NOT NULL,
                        deleted BOOLEAN NOT NULL DEFAULT FALSE,
                        deleted_at TIMESTAMP NULL,
                        created_by BIGINT,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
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
        configuration.addMapper(AlertRuleMapper.class);
        configuration.addMapper(AlertStateMapper.class);
        configuration.addMapper(AlertRecordMapper.class);
        parseMapper(configuration, "mapper/alert/AlertRuleMapper.xml");
        parseMapper(configuration, "mapper/alert/AlertStateMapper.xml");
        parseMapper(configuration, "mapper/alert/AlertRecordMapper.xml");
        session = new SqlSessionFactoryBuilder().build(configuration).openSession(true);
        ruleMapper = session.getMapper(AlertRuleMapper.class);
        evaluationService = new AlertEvaluationServiceImpl(ruleMapper, session.getMapper(AlertStateMapper.class),
                session.getMapper(AlertRecordMapper.class), new AlertStateMachine(), eventPublisher, outboxService,
                triggeredEnvelopeFactory, resolvedEnvelopeFactory, CLOCK);
        ruleService = new AlertRuleServiceImpl(ruleMapper, CLOCK, evaluationService);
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

    /** 删除规则：未恢复的告警变为已恢复，状态行收口，并发恢复事件。 */
    @Test
    void deletingRuleShouldResolveItsActiveAlert() throws Exception {
        AlertRuleVo rule = ruleService.createRule(cpuAbove("80", 1), 10L);
        evaluationService.evaluate(metrics("90"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'unread'"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states"));

        ruleService.deleteRule(rule.getId());

        assertEquals(0, count("SELECT COUNT(*) FROM alert_records WHERE status <> 'resolved' OR resolved_at IS NULL"));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_states"));
        verify(eventPublisher).publishEvent(any(AlertResolvedEvent.class));
        verify(outboxService).enqueue(eq(AlertResolvedEnvelopeFactory.EVENT_TYPE),
                eq(AlertResolvedEnvelopeFactory.ROUTING_KEY), any(), any());
    }

    /** 停用规则：同样收口；之后重新启用，再次越界要能重新触发。 */
    @Test
    void disablingRuleShouldResolveItsAlertAndReEnabledRuleCanTriggerAgain() throws Exception {
        AlertRuleVo rule = ruleService.createRule(cpuAbove("80", 1), 10L);
        evaluationService.evaluate(metrics("90"));

        ruleService.updateRule(rule.getId(), update("80", false));

        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'resolved' AND resolved_at IS NOT NULL"));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_states"));

        ruleService.updateRule(rule.getId(), update("80", true));
        evaluationService.evaluate(metrics("95"));

        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'unread'"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));
    }

    /** 停用规则时，还没触发告警的逃逸窗口计数行一并删掉，不发恢复事件。 */
    @Test
    void disablingRuleShouldDropItsCountingRowWithoutEvents() throws Exception {
        AlertRuleVo rule = ruleService.createRule(cpuAbove("80", 3), 10L);
        evaluationService.evaluate(metrics("90"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE active = FALSE"));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_records"));

        ruleService.updateRule(rule.getId(), update("80", false));

        assertEquals(0, count("SELECT COUNT(*) FROM alert_states"));
        verifyNoInteractions(eventPublisher, outboxService);
    }

    /**
     * 对账只收口「规则已停用、已软删、行已不存在」的状态行，启用规则的不动；
     * 每轮最多处理 limit 条，其余留到下一轮。
     */
    @Test
    void reconcileShouldCloseOnlyStatesOfRulesThatAreInactive() throws Exception {
        AlertRuleVo enabled = ruleService.createRule(cpuAbove("80", 1), 10L);
        AlertRuleVo disabled = ruleService.createRule(cpuAbove("85", 1), 10L);
        AlertRuleVo softDeleted = ruleService.createRule(cpuAbove("90", 1), 10L);
        AlertRuleVo gone = ruleService.createRule(cpuAbove("95", 1), 10L);
        evaluationService.evaluate(metrics("99"));
        assertEquals(4, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));
        // 绕过接口改规则，重放修复前的删除/停用、以及并发窗口留下的孤儿行。
        execute("UPDATE alert_rules SET enabled = 0 WHERE id = " + disabled.getId());
        execute("UPDATE alert_rules SET deleted = TRUE WHERE id = " + softDeleted.getId());
        execute("DELETE FROM alert_rules WHERE id = " + gone.getId());

        assertEquals(3, evaluationService.reconcileStatesOfInactiveRules(100));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE rule_id = " + enabled.getId() + " AND active = TRUE"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_records WHERE status = 'unread'"));
        assertEquals(3, count("SELECT COUNT(*) FROM alert_records WHERE status = 'resolved' AND resolved_at IS NOT NULL"));
        verify(outboxService, times(3)).enqueue(eq(AlertResolvedEnvelopeFactory.EVENT_TYPE),
                eq(AlertResolvedEnvelopeFactory.ROUTING_KEY), any(), any());

        // limit 生效：两条孤儿分两轮收口，启用规则的状态行始终不动。
        AlertRuleVo limited = ruleService.createRule(cpuAbove("70", 1), 10L);
        AlertRuleVo other = ruleService.createRule(cpuAbove("60", 1), 10L);
        evaluationService.evaluate(metrics("99"));
        execute("UPDATE alert_rules SET enabled = 0 WHERE id IN (" + limited.getId() + "," + other.getId() + ")");
        assertEquals(3, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));

        assertEquals(1, evaluationService.reconcileStatesOfInactiveRules(1));
        assertEquals(2, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));
        assertEquals(1, evaluationService.reconcileStatesOfInactiveRules(1));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE active = TRUE"));
        assertEquals(1, count("SELECT COUNT(*) FROM alert_states WHERE rule_id = " + enabled.getId()));
    }

    private int count(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }

    private void execute(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static CreateAlertRuleRequest cpuAbove(String threshold, int confirmCount) {
        CreateAlertRuleRequest request = new CreateAlertRuleRequest();
        request.setServerId(SERVER_ID);
        request.setMetric("cpu");
        request.setOperator(">");
        request.setThresholdValue(new BigDecimal(threshold));
        request.setLevel("warning");
        request.setConfirmCount(confirmCount);
        return request;
    }

    private static UpdateAlertRuleRequest update(String threshold, boolean enabled) {
        UpdateAlertRuleRequest request = new UpdateAlertRuleRequest();
        request.setThresholdValue(new BigDecimal(threshold));
        request.setLevel("warning");
        request.setEnabled(enabled);
        return request;
    }

    private static MetricsLatestVo metrics(String cpu) {
        MetricsLatestVo vo = new MetricsLatestVo();
        vo.setServerId(SERVER_ID);
        vo.setCpuPercent(new BigDecimal(cpu));
        return vo;
    }

    private static void parseMapper(Configuration configuration, String resource) throws Exception {
        try (var mapperXml = Resources.getResourceAsReader(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
    }
}
