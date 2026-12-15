package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证后端审计第一轮 #18：V64 的 cancel_reason 列，以及超时扫描取消过期的排队作业。
 *
 * <p>与 MergeBuildMySqlValidationIT 同样手工装配 ProjectRunService（mock ProjectAccess），JdbcTemplate
 * 用注入的 MySQL。数据库守卫复用 MergeBuildMySqlValidationIT.TargetDatabaseGuard。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = MergeBuildMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ProjectRunMySqlValidationIT {

    /** 高位段 ID 避免与真实数据冲突；@AfterEach 只清理本类写入的行。 */
    private static final long PROJECT = 9100081L;
    private static final long NODE = 9100082L;
    private static final long USER = 9100083L;
    private static final LocalDateTime CREATED = LocalDateTime.of(2099, 1, 1, 7, 30);

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** 扫描线程发出取消语句之前置位，用来固定它与派发事务的先后。 */
    private final CountDownLatch sweepStarted = new CountDownLatch(1);

    private TransactionTemplate tx;

    private SettableClock clock;

    private ProjectRunService runs;

    @BeforeEach
    void open() {
        close();
        tx = new TransactionTemplate(transactionManager);
        clock = new SettableClock(CREATED.plusMinutes(29).plusSeconds(59).toInstant(ZoneOffset.UTC));
        var access = mock(ProjectAccess.class);
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        runs = new ProjectRunService(new ProjectRunStore(new SweepNotifyingJdbcTemplate()), access,
                new SourceBaselineService(jdbcTemplate, access, new SourceSyncStore(jdbcTemplate)), clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
    }

    @AfterEach
    void close() {
        if (jdbcTemplate != null) {
            jdbcTemplate.update("DELETE FROM project_job_quotas WHERE project_id = ?", PROJECT);
            jdbcTemplate.update("DELETE FROM project_nodes WHERE project_id = ?", PROJECT);
            jdbcTemplate.update("DELETE FROM project_runs WHERE project_id = ?", PROJECT);
        }
    }

    /** V64 在真实 MySQL 上加出可空的 cancel_reason 列，历史语义不受影响：新插入的作业该列为 NULL。 */
    @Test
    void v64AddsNullableCancelReasonColumnOnMySql() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '64' AND success = 1",
                Integer.class));
        Map<String, Object> column = jdbcTemplate.queryForMap("""
                SELECT column_type, is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_runs' AND column_name = 'cancel_reason'
                """);
        assertEquals("varchar(32)", column.get("column_type"));
        assertEquals("YES", column.get("is_nullable"));

        String id = insertRun("queued", CREATED);

        assertNull(row(id).get("cancel_reason"));
        assertNull(runs.read(PROJECT, id).cancelReason());
    }

    /** 超时扫描在 MySQL 上只取消过了截止时间的排队作业，并写明原因；其它状态的行不动。 */
    @Test
    void sweepCancelsOnlyExpiredQueuedRunsOnMySql() {
        String expired = insertRun("queued", CREATED);
        String fresh = insertRun("queued", CREATED.plusMinutes(45));
        String userCancelled = insertRun("cancelled", CREATED);
        String dispatched = insertRun("dispatched", CREATED);
        clock.set(CREATED.plusMinutes(65).toInstant(ZoneOffset.UTC));

        runs.expireStaleRuns();

        assertRow(expired, "cancelled", "deadline_exceeded");
        assertRow(fresh, "queued", null);
        // 用户取消的作业不会被扫描改写成服务端原因。
        assertRow(userCancelled, "cancelled", null);
        // 截止时间加 5 分钟宽限后仍无回执的活跃作业照旧转 uncertain。
        assertRow(dispatched, "uncertain", null);
    }

    /**
     * 扫描与派发撞上同一行：派发事务在截止时间前锁住队首作业，扫描在截止时间后开始。
     * 扫描要等派发事务提交，然后看到作业已派发，不再取消它。
     */
    @Test
    void sweepWaitsForTheDispatchingTransactionAndKeepsTheDispatchedRunOnMySql() throws Exception {
        String id = insertRun("queued", CREATED);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 派发线程：07:59:59 节点来取作业，截止时间是 08:00:00，作业被派发；事务先不提交。
            Future<String> dispatch = pool.submit(() -> tx.execute(ignored -> {
                String type = runs.next(NODE).orElseThrow().type();
                locked.countDown();
                await(release);
                return type;
            }));
            assertTrue(locked.await(30, TimeUnit.SECONDS));
            // 扫描线程：过了截止时间才开始，并且在那一行仍被派发事务锁着的时候发出更新语句。
            clock.set(CREATED.plusMinutes(30).plusSeconds(1).toInstant(ZoneOffset.UTC));
            Future<?> sweep = pool.submit(runs::expireStaleRuns);
            assertTrue(sweepStarted.await(30, TimeUnit.SECONDS));
            release.countDown();

            assertEquals("job.execute", dispatch.get(30, TimeUnit.SECONDS));
            sweep.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertRow(id, "dispatched", null);
    }

    /**
     * 同一环境上限 1 时两个事务并发创建：只有一个放行，另一个看到已提交的作业并返回 40917。
     * 也核对 Flyway V88 建出了配额表。
     */
    @Test
    void concurrentCreatesRespectTheQuotaOnMySql() throws Exception {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '88' AND success = 1", Integer.class));
        jdbcTemplate.update("INSERT INTO project_nodes(server_id, project_id, environment) VALUES (?,?,'test')",
                NODE, PROJECT);
        runs.setQuota(PROJECT, USER, "test", 1);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<String> attempt = () -> {
                start.await(30, TimeUnit.SECONDS);
                try {
                    return tx.execute(ignored -> runs.create(PROJECT, USER,
                            new RunRequest(NODE, "orders", "a".repeat(40), UUID.randomUUID(), null))).jobId();
                } catch (BusinessException e) {
                    return e.getErrorCode().name();
                }
            };
            Future<String> first = pool.submit(attempt);
            Future<String> second = pool.submit(attempt);
            start.countDown();
            List<String> results = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("JOB_QUOTA_REACHED"::equals).count());
            assertEquals(1, results.stream().filter(value -> !"JOB_QUOTA_REACHED".equals(value)).count());
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM project_runs WHERE project_id = ? AND environment = 'test'",
                    Integer.class, PROJECT));
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private void assertRow(String jobId, String status, String cancelReason) {
        Map<String, Object> row = row(jobId);
        assertEquals(status, row.get("status"));
        assertEquals(cancelReason, row.get("cancel_reason"));
    }

    private Map<String, Object> row(String jobId) {
        return jdbcTemplate.queryForMap(
                "SELECT status, cancel_reason FROM project_runs WHERE job_id = ?", jobId);
    }

    private String insertRun(String status, LocalDateTime createdAt) {
        String id = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, status, created_at)
                VALUES (?, ?, ?, ?, ?, 'orders', ?, ?, ?)
                """, id, UUID.randomUUID().toString(), PROJECT, USER, NODE, "a".repeat(40), status, createdAt);
        return id;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for the sweep to start");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    /** 作业存储用的 JdbcTemplate：取消排队作业的语句发往 MySQL 之前先置位，其余行为不变。 */
    private final class SweepNotifyingJdbcTemplate extends JdbcTemplate {
        SweepNotifyingJdbcTemplate() {
            super(dataSource);
        }

        @Override
        public int update(String sql, Object... args) throws DataAccessException {
            if (sql.contains("status = 'queued'")) {
                sweepStarted.countDown();
            }
            return super.update(sql, args);
        }
    }

    /** 可以拨动的时钟：让派发和扫描分别看到截止时间前后的时刻。 */
    private static final class SettableClock extends Clock {
        private volatile Instant instant;

        SettableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
