package cloide.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import cloide.server.module.auth.mapper.AuthBootstrapStateMapper;
import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.server.mapper.ServerMapper;
import cloide.server.module.server.mapper.SshTestHistoryMapper;
import cloide.server.module.metrics.mapper.MetricsMapper;
import cloide.server.module.metrics.outbox.OutboxMapper;
import cloide.server.module.metrics.mapper.MetricsCleanupMapper;
import cloide.server.module.alert.mapper.AlertNotificationCleanupMapper;
import cloide.server.module.metrics.outbox.OutboxCleanupMapper;
import cloide.server.module.metrics.mapper.IngestionCleanupMapper;
import cloide.server.module.alert.mapper.AlertNotificationMapper;
import cloide.server.module.alert.mapper.AlertRuleMapper;
import cloide.server.module.alert.consume.ConsumeRecordMapper;
import cloide.server.module.alert.consume.ConsumeRecordCleanupMapper;
import cloide.server.module.alert.mapper.AlertRecordMapper;
import cloide.server.module.alert.mapper.AlertRecordCleanupMapper;
import cloide.server.module.alert.mapper.AlertStateMapper;
import cloide.server.module.terminal.mapper.TerminalSessionMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration"
})
@MockitoBean(types = org.springframework.jdbc.core.JdbcTemplate.class)
// 没有数据库：数据库时区自检（后端审计 #09）的结果用替身代替。
@MockitoBean(types = cloide.server.config.DatabaseTimeZoneGuard.Verified.class)
class CloideShellApplicationTests {

    @MockitoBean
    private DataSource dataSource;

    @MockitoBean
    private UserMapper userMapper;

    // 使用模拟初始化状态 Mapper，避免上下文测试创建真实 MyBatis 会话依赖。
    @MockitoBean
    private AuthBootstrapStateMapper authBootstrapStateMapper;

    // 使用模拟服务器 Mapper，避免新增服务器 Mapper 扫描后创建真实 MyBatis 会话依赖。
    @MockitoBean
    private ServerMapper serverMapper;

    // 替代全局 Mapper 扫描注册的 SSH 测试历史 Mapper，避免加载真实 MyBatis 会话工厂。
    @MockitoBean
    private SshTestHistoryMapper sshTestHistoryMapper;

    @MockitoBean
    private MetricsMapper metricsMapper;

    @MockitoBean
    private MetricsCleanupMapper metricsCleanupMapper;

    // 替代全局 Mapper 扫描注册的指标幂等接收记录清理 Mapper。
    @MockitoBean
    private IngestionCleanupMapper ingestionCleanupMapper;

    // 替代全局 Mapper 扫描注册的 Outbox 清理 Mapper，避免加载真实 MyBatis 会话工厂。
    @MockitoBean
    private OutboxCleanupMapper outboxCleanupMapper;

    // 替代全局 Mapper 扫描注册的通知投递清理 Mapper，避免加载真实 MyBatis 会话工厂。
    @MockitoBean
    private AlertNotificationCleanupMapper alertNotificationCleanupMapper;

    // 替代全局 Mapper 扫描注册的消费幂等记录清理 Mapper。
    @MockitoBean
    private ConsumeRecordCleanupMapper consumeRecordCleanupMapper;

    // 替代全局 Mapper 扫描注册的告警记录清理 Mapper。
    @MockitoBean
    private AlertRecordCleanupMapper alertRecordCleanupMapper;


    // 使用模拟告警 Mapper，避免新增告警模块 Mapper 扫描后创建真实 MyBatis 会话依赖。
    @MockitoBean
    private AlertRuleMapper alertRuleMapper;

    @MockitoBean
    private AlertRecordMapper alertRecordMapper;
    @MockitoBean
    private AlertNotificationMapper alertNotificationMapper;

    @MockitoBean
    private AlertStateMapper alertStateMapper;

    // 使用模拟终端 Mapper，避免 V12 Mapper 扫描后创建真实 MyBatis 会话依赖。
    @MockitoBean
    private TerminalSessionMapper terminalSessionMapper;

    @MockitoBean
    private PlatformTransactionManager transactionManager;
    @MockitoBean
    private OutboxMapper outboxMapper;
    @MockitoBean
    private ConsumeRecordMapper consumeRecordMapper;


    @Test
    void contextLoads() {
        // Verifies that the Spring application context can start.
    }

    @Autowired
    private org.springframework.scheduling.TaskScheduler taskScheduler;

    /** 后端审计 #10：调度器必须是按配置建池的线程池调度器，不能退回只有 1 个线程的默认值。 */
    @Test
    void schedulerUsesTheConfiguredPoolInsteadOfASingleThread() {
        assertInstanceOf(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class, taskScheduler);
        assertEquals(4, ((org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler) taskScheduler).getPoolSize());
    }

    @Autowired
    private cloide.server.websocket.AgentConnectionRegistry agentConnectionRegistry;

    @Autowired
    private cloide.server.websocket.TerminalRelayLifecycleService terminalRelayLifecycleService;

    /** 后端审计 #13：注册表靠延迟注入拿到终端收口服务，撤销令牌时才会收口终端会话。 */
    @Test
    @SuppressWarnings("unchecked")
    void agentConnectionRegistryShouldBeWiredToTerminalLifecycle() {
        org.springframework.beans.factory.ObjectProvider<cloide.server.websocket.TerminalRelayLifecycleService> provider =
                (org.springframework.beans.factory.ObjectProvider<cloide.server.websocket.TerminalRelayLifecycleService>)
                        org.springframework.test.util.ReflectionTestUtils.getField(agentConnectionRegistry, "terminalLifecycle");

        assertNotNull(provider);
        assertSame(terminalRelayLifecycleService, provider.getIfAvailable());
    }
}
