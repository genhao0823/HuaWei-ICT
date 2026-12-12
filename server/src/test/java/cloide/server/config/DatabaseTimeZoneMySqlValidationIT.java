package cloide.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.module.command.entity.CommandRunEntity;
import cloide.server.module.command.mapper.CommandRunMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证后端审计 #09：数据库会话时区固定为 UTC。
 *
 * <p>一次性实例要带 {@code TZ=Asia/Shanghai} 启动，这才是缺陷环境：MySQL 自己的时间比 UTC 快 8 小时，
 * 而应用按 UTC 读写。第一个用例检查这个前提，不成立时整类失败，避免在 UTC 实例上得到虚假的通过。</p>
 *
 * <p>经应用连接池：会话时区是 UTC、自检通过、数据库生成的时间等于 UTC 时间、按时刻写入的参数落成
 * UTC 字面量、超时扫描能命中 90 秒前就没动静的运行。另起不走连接池的连接做对照：旧的数据源 URL
 * 能重现缺陷，自检也会拒绝它。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {"cloide.ai.enabled=true", "cloide.ai.command.enabled=true"})
@ContextConfiguration(initializers = DatabaseTimeZoneMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class DatabaseTimeZoneMySqlValidationIT {

    private static final long PROPOSER_ID = 9100071L;
    private static final long SERVER_ID = 9100072L;

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private CommandRunMapper commandRunMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final List<Long> insertedRunIds = new ArrayList<>();

    /** 前提：这台 MySQL 自己的时区不是 UTC。是 UTC 的话下面的用例证明不了缺陷已修。 */
    @Test
    void serverDefaultTimeZoneIsNotUtc() {
        long offsetMinutes = directConnection("connectionTimeZone=UTC")
                .queryForObject("SELECT TIMESTAMPDIFF(MINUTE, UTC_TIMESTAMP(), NOW())", Long.class);

        assertNotEquals(0L, offsetMinutes,
                "这台 MySQL 的默认时区是 UTC，验证不了后端审计 #09；一次性实例请带 TZ=Asia/Shanghai 启动");
    }

    /** 经应用连接池：会话时区是 UTC，启动自检通过。 */
    @Test
    void applicationPoolRunsItsSessionInUtc() {
        assertEquals("+00:00", jdbcTemplate.queryForObject("SELECT @@session.time_zone", String.class));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), NOW(6))", Long.class));

        DatabaseTimeZoneGuard.Verified verified = DatabaseTimeZoneGuard.verify(jdbcTemplate);

        assertTrue(Math.abs(verified.sessionOffsetSeconds()) <= DatabaseTimeZoneGuard.TOLERANCE_SECONDS,
                String.valueOf(verified));
        assertTrue(Math.abs(verified.driverOffsetSeconds()) <= DatabaseTimeZoneGuard.TOLERANCE_SECONDS,
                String.valueOf(verified));
    }

    /** 数据库生成的时间（CURRENT_TIMESTAMP，列默认值用的就是它）等于 UTC 当前时间。 */
    @Test
    void databaseGeneratedTimeIsUtc() {
        LocalDateTime generated = jdbcTemplate.queryForObject(
                "SELECT CAST(CURRENT_TIMESTAMP(6) AS DATETIME(6))", LocalDateTime.class);

        assertNearUtcNow(generated, Duration.ZERO, Duration.ofMinutes(1));
    }

    /** 按时刻写入的参数（Timestamp.from(instant)）落成 UTC 字面量，与按字面量写入的时间同一口径。 */
    @Test
    void instantParametersLandAsUtcWallClock() {
        Instant instant = Instant.parse("2026-12-12T02:00:00Z");

        LocalDateTime stored = jdbcTemplate.queryForObject(
                "SELECT CAST(? AS DATETIME(6))", LocalDateTime.class, Timestamp.from(instant));

        assertEquals(LocalDateTime.of(2026, 12, 12, 2, 0), stored);
    }

    /**
     * 卡片的现象：命令超时扫描要约 8 小时才生效。updated_at 由数据库生成，回拨 2 分钟后，
     * 按 UTC 阈值（90 秒）扫描要能命中。整个步骤在一个事务里做，后台的超时扫描插不进来。
     */
    @Test
    void timeoutSweepHitsRunWhoseDatabaseTimeIsTwoMinutesOld() {
        CommandRunEntity run = executingRun();
        commandRunMapper.insertRun(run);
        insertedRunIds.add(run.getId());

        transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("""
                    UPDATE ai_command_runs SET updated_at = DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 2 MINUTE) WHERE id = ?
                    """, run.getId());
            assertNearUtcNow(jdbcTemplate.queryForObject(
                    "SELECT updated_at FROM ai_command_runs WHERE id = ?", LocalDateTime.class, run.getId()),
                    Duration.ofMinutes(2), Duration.ofMinutes(1));

            List<Long> timedOut = commandRunMapper.selectTimeoutIds(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(90), 10);

            assertTrue(timedOut.contains(run.getId()), "按 UTC 阈值 90 秒扫描没有命中，结果=" + timedOut);
        });
    }

    /** 对照：同样的步骤在旧数据源 URL 的连接上扫不到，updated_at 落在 UTC 的未来。 */
    @Test
    void legacyConnectionStillShowsTheDefect() {
        CommandRunEntity run = executingRun();
        commandRunMapper.insertRun(run);
        insertedRunIds.add(run.getId());
        JdbcTemplate legacy = directConnection("serverTimezone=Asia/Shanghai");

        legacy.update("""
                UPDATE ai_command_runs SET updated_at = DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 2 MINUTE) WHERE id = ?
                """, run.getId());

        LocalDateTime updated = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM ai_command_runs WHERE id = ?", LocalDateTime.class, run.getId());
        assertTrue(updated.isAfter(LocalDateTime.now(ZoneOffset.UTC)), "旧连接上 updated_at=" + updated);
        assertFalse(commandRunMapper.selectTimeoutIds(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(90), 10)
                .contains(run.getId()));
    }

    /** 自检拒绝会话时区不是 UTC 的连接：旧 URL 就是这一种。 */
    @Test
    void guardRejectsConnectionWhoseSessionIsNotUtc() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(directConnection("serverTimezone=Asia/Shanghai")));

        assertTrue(failure.getMessage().contains("会话时区不是 UTC"), failure.getMessage());
    }

    /** 自检也拒绝「会话是 UTC、驱动仍按别的时区换算」的连接：只改会话时区不够。 */
    @Test
    void guardRejectsConnectionWhoseDriverZoneIsNotUtc() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(directConnection(
                        "connectionTimeZone=Asia/Shanghai&sessionVariables=time_zone=%27%2B00:00%27")));

        assertTrue(failure.getMessage().contains("连接时区不是 UTC"), failure.getMessage());
    }

    /** 清理本类插入的命令运行记录。 */
    @AfterEach
    void tearDown() {
        for (Long id : insertedRunIds) {
            jdbcTemplate.update("DELETE FROM ai_command_runs WHERE id = ?", id);
        }
        insertedRunIds.clear();
    }

    private CommandRunEntity executingRun() {
        CommandRunEntity run = new CommandRunEntity();
        run.setExecutionId(UUID.randomUUID().toString());
        run.setProposerId(PROPOSER_ID);
        run.setServerId(SERVER_ID);
        run.setTemplateId("service_status");
        run.setParamsJson("{}");
        run.setParamsHash("a".repeat(64));
        run.setRenderedCommand("systemctl status x");
        run.setSource("manual");
        run.setStatus("executing");
        run.setRiskLevel("low");
        run.setApprovalMode("manual");
        run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return run;
    }

    /** 断言一个 UTC 字面量比 UTC 当前时间早 expectedAge，允许正负 tolerance 的误差。 */
    private static void assertNearUtcNow(LocalDateTime value, Duration expectedAge, Duration tolerance) {
        Duration age = Duration.between(value, LocalDateTime.now(ZoneOffset.UTC));
        Duration drift = age.minus(expectedAge).abs();
        assertTrue(drift.compareTo(tolerance) <= 0,
                "时间=" + value + "，距 UTC 当前时间=" + age + "，期望约=" + expectedAge);
    }

    /** 不经过应用连接池，按给定参数直连同一个库；每次操作用一条独立连接，用完即关。 */
    private static JdbcTemplate directConnection(String connectionParameters) {
        String url = "jdbc:mysql://" + System.getenv("DB_HOST") + ":" + System.getenv("DB_PORT")
                + "/" + System.getenv("DB_NAME")
                + "?useSSL=false&allowPublicKeyRetrieval=true&" + connectionParameters;
        return new JdbcTemplate(new DriverManagerDataSource(url, System.getenv("DB_USER"), System.getenv("DB_PASSWORD")));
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
