package cloide.server.module.command.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cloide.server.common.ErrorCode;
import cloide.server.module.command.entity.CommandRunEntity;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * 命令运行状态机的 SQL 条件回归（后端审计 #05）。表结构取自迁移脚本 V29，V33 增加的两列按其定义
 * 手工补上；走真实 Mapper XML，验证“下发失败置 failed”和“超时扫描”各自能从哪些状态流转。
 */
class CommandRunMapperMybatisTests {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 25, 12, 0);
    private static final int OFFLINE = ErrorCode.COMMAND_AGENT_OFFLINE.getCode();
    private static final int TIMEOUT = ErrorCode.COMMAND_EXECUTION_TIMEOUT.getCode();

    private PooledDataSource dataSource;
    private SqlSession session;
    private CommandRunMapper mapper;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:command_run_mapper;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS ai_command_auto_approval_policies");
            statement.execute("DROP TABLE IF EXISTS ai_command_runs");
        }
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V29__create_ai_command_runs.sql")).execute(dataSource);
        // V29 直接取迁移脚本；V33 的多列 ALTER 带 AFTER，H2 不接受，按它的两列定义手工补上。
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE ai_command_runs ADD COLUMN risk_level VARCHAR(8) NOT NULL DEFAULT 'low'");
            statement.execute(
                    "ALTER TABLE ai_command_runs ADD COLUMN approval_mode VARCHAR(12) NOT NULL DEFAULT 'manual'");
        }
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(CommandRunMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/command/CommandRunMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/command/CommandRunMapper.xml", configuration.getSqlFragments()).parse();
        }
        session = new SqlSessionFactoryBuilder().build(configuration).openSession(true);
        mapper = session.getMapper(CommandRunMapper.class);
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

    /** 审批后下发失败：markFailed 只把 approved 置为 failed，对其他状态影响 0 行。 */
    @Test
    void markFailedShouldOnlySettleApprovedRuns() throws Exception {
        CommandRunEntity approved = run("pending_approval");
        CommandRunEntity pending = run("pending_approval");
        CommandRunEntity executing = run("executing");
        assertEquals(1, mapper.approveRun(approved.getId(), 1L, NOW));

        assertEquals(1, mapper.markFailed(approved.getId(), OFFLINE, NOW.plusSeconds(1)));
        assertEquals(0, mapper.markFailed(pending.getId(), OFFLINE, NOW.plusSeconds(1)));
        assertEquals(0, mapper.markFailed(executing.getId(), OFFLINE, NOW.plusSeconds(1)));

        CommandRunEntity failed = mapper.selectRunById(approved.getId());
        assertEquals("failed", failed.getStatus());
        assertEquals(OFFLINE, failed.getErrorCode().intValue());
        assertEquals(NOW.plusSeconds(1), failed.getCompletedAt());
        assertEquals("pending_approval", status(pending));
        assertEquals("executing", status(executing));
    }

    /** 超时扫描同时收敛卡住的 approved 和过期的 executing，不碰新行和终态行。 */
    @Test
    void timeoutScanShouldCoverApprovedAndExecutingRuns() throws Exception {
        CommandRunEntity stuckApproved = run("approved");
        CommandRunEntity staleExecuting = run("executing");
        CommandRunEntity freshApproved = run("approved");
        CommandRunEntity settled = run("succeeded");
        touch(stuckApproved, NOW.minusHours(1));
        touch(staleExecuting, NOW.minusHours(1));
        touch(settled, NOW.minusHours(1));

        assertEquals(List.of(stuckApproved.getId(), staleExecuting.getId()),
                mapper.selectTimeoutIds(NOW.minusMinutes(10), 500));
        // 置超时只按状态保护、不判断时间，时间过滤在选取语句里；终态行即使被传进来也不改写。
        assertEquals(2, mapper.markTimeoutByIds(
                List.of(stuckApproved.getId(), staleExecuting.getId(), settled.getId()), TIMEOUT, NOW));

        assertEquals("timeout", status(stuckApproved));
        assertEquals("timeout", status(staleExecuting));
        assertEquals("approved", status(freshApproved));
        assertEquals("succeeded", status(settled));
    }

    /** 回填只作用于 approved/executing；行已终态时影响 0 行，服务层据此判断它是否已被并发流转。 */
    @Test
    void completeRunShouldReportWhenRowIsAlreadySettled() throws Exception {
        CommandRunEntity executing = run("executing");

        assertEquals(1, mapper.completeRun(
                executing.getExecutionId(), "succeeded", "{}", 0, false, 120L, null, NOW));
        assertEquals(0, mapper.completeRun(
                executing.getExecutionId(), "failed", "{}", 1, false, 120L, 1, NOW));

        assertEquals("succeeded", status(executing));
    }

    /**
     * 后端审计 #21：节点 7 的回执能回填节点 7 的运行；带着节点 42 的回执不能。
     * 走真实 Mapper XML 和真实 CommandRunService，不 Mock Mapper。
     */
    @Test
    void completeShouldOnlyAcceptReceiptsFromTheRunsOwnServer() throws Exception {
        CommandRunEntity executing = run("executing");
        var properties = new cloide.server.config.AppProperties();
        properties.getAi().getCommand().setEnabled(true);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var service = new cloide.server.module.command.CommandRunService(mapper,
                new cloide.server.module.command.CommandTemplateRegistry(),
                org.mockito.Mockito.mock(cloide.server.module.command.CommandTransport.class),
                org.mockito.Mockito.mock(cloide.server.module.server.service.ServerService.class),
                properties, json, java.time.Clock.systemUTC(),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                        .getBeanProvider(cloide.server.module.command.CommandAutoApprovalNotifier.class),
                Runnable::run);

        // 另一个节点的回执：状态不变。
        service.complete(json.readTree("""
                {"execution_id":"%s","server_id":42,"success":true,"exit_code":0,
                 "stdout":"ok","stderr":"","truncated":false,"duration_ms":10}
                """.formatted(executing.getExecutionId())));
        assertEquals("executing", status(executing));

        // 运行所属节点自己的回执：正常落终态。
        service.complete(json.readTree("""
                {"execution_id":"%s","server_id":7,"success":true,"exit_code":0,
                 "stdout":"ok","stderr":"","truncated":false,"duration_ms":10}
                """.formatted(executing.getExecutionId())));
        assertEquals("succeeded", status(executing));
    }

    /** 插入一条运行记录，并把 updated_at 固定到 NOW，避免库时间混进超时判断。 */
    private CommandRunEntity run(String status) throws Exception {
        CommandRunEntity run = new CommandRunEntity();
        run.setExecutionId(UUID.randomUUID().toString());
        run.setProposerId(1L);
        run.setServerId(7L);
        run.setTemplateId("service_status");
        run.setParamsJson("{\"unit\":\"nginx.service\"}");
        run.setParamsHash("a".repeat(64));
        run.setRenderedCommand("systemctl status nginx.service");
        run.setStatus(status);
        run.setSource("manual");
        run.setRiskLevel("low");
        run.setApprovalMode("manual");
        run.setExpiresAt(NOW.plusMinutes(15));
        run.setCreatedAt(NOW);
        assertEquals(1, mapper.insertRun(run));
        touch(run, NOW);
        return run;
    }

    /** updated_at 平时由数据库的 ON UPDATE 维护，这里显式回拨来模拟“卡了多久”。 */
    private void touch(CommandRunEntity run, LocalDateTime updatedAt) throws Exception {
        try (Connection connection = dataSource.getConnection();
                var statement = connection.prepareStatement("UPDATE ai_command_runs SET updated_at = ? WHERE id = ?")) {
            statement.setObject(1, updatedAt);
            statement.setLong(2, run.getId());
            assertEquals(1, statement.executeUpdate());
        }
    }

    private String status(CommandRunEntity run) {
        return mapper.selectRunById(run.getId()).getStatus();
    }
}
