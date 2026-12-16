package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证后端审计第一轮 #11：同一 requestId 的编码任务并发创建时，
 * 后到的事务读到先到的事务提交的行，返回同一个任务，不返回 500。
 * 同时验证同仓库并发轮询只允许一个 worker 领取任务。
 *
 * <p>按 CodingServiceTests 的装配方式手工 new CodingService（mock ProjectAccess），JdbcTemplate
 * 用注入的 MySQL。两个事务各用自己的线程和连接，先后顺序由屏障固定。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = CodingServiceMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class CodingServiceMySqlValidationIT {

    /** 高位段 ID 避免与真实数据冲突；@AfterEach 只清理本类写入的行。 */
    private static final long PROJECT = 9100091L;
    private static final long NODE = 9100092L;
    private static final long USER = 9100093L;
    // last_seen 为 TIMESTAMP(6)，固定测试时间必须处于 MySQL TIMESTAMP 的 2038 上限范围内。
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T08:00:00Z"), ZoneOffset.UTC);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** 输家的事务在 INSERT 之前完成了一次普通读取（建立读视图）之后置位。 */
    private final CountDownLatch readViewEstablished = new CountDownLatch(1);

    private TransactionTemplate tx;

    private CodingService service;

    private ProjectAccess access;

    @BeforeEach
    void open() {
        close();
        tx = new TransactionTemplate(transactionManager);
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new cloide.server.security.AuthenticatedUser(
                USER, "developer", "user", "approved", null, null));
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        service = new CodingService(jdbcTemplate, access, new ObjectMapper(), CLOCK,
                new SourceBaselineService(jdbcTemplate, access, new SourceSyncStore(jdbcTemplate)), null);
    }

    @AfterEach
    void close() {
        if (jdbcTemplate != null) {
            jdbcTemplate.update("DELETE FROM project_coding_tasks WHERE project_id = ?", PROJECT);
        }
    }

    /**
     * 先到的事务插入一行后先不提交。后到的事务用同一个 requestId 创建：create() 开头的 requireRun() 会先做一次
     * 普通读取，在生产环境里它查询节点授权，并由此建立 REPEATABLE READ 的读视图，这时还看不到先到的那一行。
     * 后到的事务的 INSERT 要等先到的事务提交才返回；随后的读取必须读到先到的事务提交的那一行，返回同一个任务。
     * 修复前后到的事务用普通 SELECT 沿用旧读视图，读到空列表并抛出 IndexOutOfBoundsException。
     */
    @Test
    void concurrentReplayOfTheSameRequestReturnsTheWinnersTaskOnMySql() throws Exception {
        CodingController.Create body = new CodingController.Create(UUID.randomUUID(), NODE, "orders",
                "a".repeat(40), "edit", null, false, null);
        CountDownLatch winnerInserted = new CountDownLatch(1);
        CountDownLatch releaseWinner = new CountDownLatch(1);
        // 模拟 requireRun() 的授权查询：与随后的 INSERT 在同一事务、同一条连接上，用普通读取建立读视图。
        doAnswer(invocation -> {
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM project_coding_tasks WHERE project_id = ?",
                    Integer.class, PROJECT);
            readViewEstablished.countDown();
            return null;
        }).when(access).requireRun(PROJECT, NODE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> winner = pool.submit(() -> tx.execute(ignored -> {
                String taskId = service.create(PROJECT, body).taskId();
                winnerInserted.countDown();
                await(releaseWinner);
                return taskId;
            }));
            assertTrue(winnerInserted.await(30, TimeUnit.SECONDS));

            Future<String> loser = pool.submit(() -> tx.execute(ignored -> service.create(PROJECT, body).taskId()));
            // 读视图在先到的事务提交之前建立，此后才放行它提交。
            assertTrue(readViewEstablished.await(30, TimeUnit.SECONDS));
            releaseWinner.countDown();

            assertEquals(winner.get(30, TimeUnit.SECONDS), loser.get(30, TimeUnit.SECONDS));
        } finally {
            releaseWinner.countDown();
            shutdown(pool);
        }
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM project_coding_tasks WHERE project_id = ?", Integer.class, PROJECT));
    }

    @Test
    void concurrentWorkersPollTwoQueuedTasksButOnlyOneStartsOnMySql() throws Exception {
        CodingService.Task firstTask = createQueued("first queued task");
        CodingService.Task secondTask = createQueued("second queued task");
        UUID firstWorker = UUID.randomUUID();
        UUID secondWorker = UUID.randomUUID();
        CyclicBarrier simultaneousPoll = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 两个线程分别绑定各自的事务和连接，在同一屏障释放后并发轮询同一仓库。
            Future<Map<String, Object>> first = pool.submit(() -> {
                await(simultaneousPoll);
                return tx.execute(ignored -> txServicePoll(firstWorker));
            });
            Future<Map<String, Object>> second = pool.submit(() -> {
                await(simultaneousPoll);
                return tx.execute(ignored -> txServicePoll(secondWorker));
            });

            Map<String, Object> firstResult = first.get(30, TimeUnit.SECONDS);
            Map<String, Object> secondResult = second.get(30, TimeUnit.SECONDS);
            List<Map<String, Object>> results = List.of(firstResult, secondResult);
            assertEquals(1, results.stream().filter(result -> "start".equals(result.get("action"))).count());
            assertEquals(1, results.stream().filter(result -> "idle".equals(result.get("action"))).count());
            Map<String, Object> dispatched = results.stream()
                    .filter(result -> "start".equals(result.get("action"))).findFirst().orElseThrow();
            assertTrue(Set.of(firstTask.taskId(), secondTask.taskId()).contains(dispatched.get("taskId")));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM project_coding_tasks WHERE project_id=? AND status='running'",
                    Integer.class, PROJECT));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM project_coding_tasks WHERE project_id=? AND status='queued'",
                    Integer.class, PROJECT));
            String expectedWorker = "start".equals(firstResult.get("action"))
                    ? firstWorker.toString() : secondWorker.toString();
            assertEquals(expectedWorker, jdbcTemplate.queryForObject(
                    "SELECT worker_id FROM project_coding_tasks WHERE project_id=? AND status='running'",
                    String.class, PROJECT));
        } finally {
            shutdown(pool);
        }
    }

    private Map<String, Object> txServicePoll(UUID worker) {
        return service.poll(NODE, new CodingNodeController.Poll(worker, PROJECT, "orders", null));
    }

    private CodingService.Task createQueued(String prompt) {
        return tx.execute(ignored -> service.create(PROJECT, new CodingController.Create(UUID.randomUUID(), NODE,
                "orders", "a".repeat(40), prompt, null, false, null)));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for the other transaction");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        } catch (BrokenBarrierException | TimeoutException exception) {
            throw new IllegalStateException("并发轮询未能在同步点会合", exception);
        }
    }

    private static void shutdown(ExecutorService pool) {
        pool.shutdownNow();
        try {
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "并发执行器应在超时前终止");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    /**
     * 与 MergeBuildMySqlValidationIT.TargetDatabaseGuard 逻辑一致的本地副本：那个类是包内可见，
     * 跨包注解引用无法编译。
     */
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
