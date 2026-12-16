package cloide.server.module.auth.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import cloide.server.config.AppProperties;
import cloide.server.module.auth.entity.AuthBootstrapStateEntity;
import cloide.server.module.auth.service.BootstrapTokenServiceImpl;
import cloide.server.security.CredentialCipher;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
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
 * 在显式隔离 MySQL 库中验证 V37 首管理员一次性初始化令牌列的 DDL、
 * saveBootstrapToken / saveBootstrapTokenIfEmpty / consumeBootstrapToken 的写入语义、
 * admin_initialized 守卫与多实例首次启动的并发收敛。
 *
 * <p>H2 单测不承担「令牌密文列读写 + 条件守卫 UPDATE」在 MySQL 方言下的
     * 行为验证职责；并发用例使用两个独立事务和相同开始屏障，明确验证数据库行锁
     * 让第二个实例读到第一个实例已提交的密文，而不是覆盖它。</p>
 */
@ActiveProfiles("test")
@SpringBootTest
@ContextConfiguration(initializers = AuthBootstrapTokenMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AuthBootstrapTokenMySqlValidationIT {

    private static final String SAMPLE_CIPHER =
            "v1:dGVzdC1jaXBoZXItc2FtcGxlLWZvci1pdC1vbmx5LW5vdC1hLXJlYWwtdG9rZW4";

    @Autowired
    private AuthBootstrapStateMapper authBootstrapStateMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CredentialCipher credentialCipher;

    @Autowired
    private AppProperties appProperties;

    private TransactionTemplate transactionTemplate;

    /** 每个用例前把状态行重置为待初始化并清空令牌列，保证用例互不依赖。 */
    @BeforeEach
    void resetStateRow() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        appProperties.getSecurity().setBootstrapToken("");
        appProperties.getSecurity().setBootstrapTokenTtlHours(0);
        clearStateRow();
    }

    /** 即使并发用例断言失败也恢复干净状态，避免启动横幅令牌泄漏到其它 IT。 */
    @AfterEach
    void cleanStateRow() {
        clearStateRow();
    }

    private void clearStateRow() {
        jdbcTemplate.update("""
                UPDATE auth_bootstrap_state
                SET admin_initialized = 0,
                    initialized_user_id = NULL,
                    initialized_at = NULL,
                    bootstrap_token_cipher = NULL,
                    bootstrap_token_generated_at = NULL,
                    bootstrap_token_consumed_at = NULL
                WHERE id = 1
                """);
    }

    /** 验证 V37 已执行且三个令牌列均已存在。 */
    @Test
    void v37ShouldAddBootstrapTokenColumns() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version = '37' AND success = 1
                """, Integer.class);
        Integer cipherColumn = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'auth_bootstrap_state'
                  AND column_name = 'bootstrap_token_cipher'
                """, Integer.class);
        Integer generatedAtColumn = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'auth_bootstrap_state'
                  AND column_name = 'bootstrap_token_generated_at'
                """, Integer.class);
        Integer consumedAtColumn = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'auth_bootstrap_state'
                  AND column_name = 'bootstrap_token_consumed_at'
                """, Integer.class);

        assertEquals(1, migrationCount);
        assertEquals(1, cipherColumn);
        assertEquals(1, generatedAtColumn);
        assertEquals(1, consumedAtColumn);
    }

    /** 验证待初始化行上令牌保存与消费的完整往返：写密文 → 读取 → 消费置空并记录时间。 */
    @Test
    void saveAndConsumeShouldRoundTripOnPendingRow() {
        assertEquals(1, authBootstrapStateMapper.saveBootstrapToken(SAMPLE_CIPHER, LocalDateTime.now()));

        AuthBootstrapStateEntity saved = authBootstrapStateMapper.selectState();
        assertEquals(SAMPLE_CIPHER, saved.getBootstrapTokenCipher());
        assertNotNull(saved.getBootstrapTokenGeneratedAt());
        assertNull(saved.getBootstrapTokenConsumedAt());

        LocalDateTime consumedAt = LocalDateTime.now();
        assertEquals(1, authBootstrapStateMapper.consumeBootstrapToken(consumedAt));

        AuthBootstrapStateEntity consumed = authBootstrapStateMapper.selectState();
        assertNull(consumed.getBootstrapTokenCipher());
        assertNotNull(consumed.getBootstrapTokenConsumedAt());
        assertNotNull(consumed.getBootstrapTokenGeneratedAt());
    }

    /** 验证 admin_initialized=1 时令牌写入被守卫拒绝，存量数据不被覆写。 */
    @Test
    void saveShouldGuardAgainstInitializedRow() {
        assertEquals(1, authBootstrapStateMapper.saveBootstrapToken(SAMPLE_CIPHER, LocalDateTime.now()));
        jdbcTemplate.update("UPDATE auth_bootstrap_state SET admin_initialized = 1 WHERE id = 1");

        assertEquals(0, authBootstrapStateMapper.saveBootstrapToken("v1:other", LocalDateTime.now()));
        assertEquals(0, authBootstrapStateMapper.saveBootstrapTokenIfEmpty("v1:other", LocalDateTime.now()));
        assertEquals(SAMPLE_CIPHER, authBootstrapStateMapper.selectState().getBootstrapTokenCipher());
    }

    /** 冷启动条件写入只可取得空密文行；后到写入不得覆盖先写密文或消费时间。 */
    @Test
    void saveIfEmptyShouldAllowOnlyTheFirstWriter() {
        LocalDateTime generatedAt = LocalDateTime.of(2026, 12, 16, 8, 0);
        assertEquals(1, authBootstrapStateMapper.saveBootstrapTokenIfEmpty(SAMPLE_CIPHER, generatedAt));
        jdbcTemplate.update("""
                UPDATE auth_bootstrap_state
                SET bootstrap_token_consumed_at = ?
                WHERE id = 1
                """, generatedAt);
        jdbcTemplate.update("UPDATE auth_bootstrap_state SET bootstrap_token_cipher = '' WHERE id = 1");
        assertEquals(1, authBootstrapStateMapper.saveBootstrapTokenIfEmpty(SAMPLE_CIPHER, generatedAt));

        assertEquals(0, authBootstrapStateMapper.saveBootstrapTokenIfEmpty("v1:other", generatedAt));
        AuthBootstrapStateEntity saved = authBootstrapStateMapper.selectState();
        assertEquals(SAMPLE_CIPHER, saved.getBootstrapTokenCipher());
        assertNull(saved.getBootstrapTokenConsumedAt());
        assertEquals(generatedAt, saved.getBootstrapTokenGeneratedAt());
    }

    /**
     * 两个模拟中控实例同时冷启动，均经真实 MyBatis、MySQL 行锁和独立事务执行。
     * 行锁串行化后只有胜方需要加密新令牌；最终密文必须能还原为该胜方明文。
     */
    @Test
    void concurrentEnsureTokenReadyShouldConvergeToOneCipher() throws Exception {
        CredentialCipher recordingCipher = spy(credentialCipher);
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T08:00:00Z"), ZoneOffset.UTC);
        BootstrapTokenServiceImpl first = new BootstrapTokenServiceImpl(
                authBootstrapStateMapper, recordingCipher, appProperties, clock);
        BootstrapTokenServiceImpl second = new BootstrapTokenServiceImpl(
                authBootstrapStateMapper, recordingCipher, appProperties, clock);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstRun = executor.submit(() -> runEnsureTokenReady(first, ready, start));
            Future<?> secondRun = executor.submit(() -> runEnsureTokenReady(second, ready, start));
            assertTrue(ready.await(10, TimeUnit.SECONDS), "两个实例应在超时前同时到达启动屏障");
            start.countDown();
            firstRun.get(20, TimeUnit.SECONDS);
            secondRun.get(20, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "并发执行器应在超时前终止");
        }

        ArgumentCaptor<String> plaintextCaptor = ArgumentCaptor.forClass(String.class);
        verify(recordingCipher, times(1)).encryptForBootstrap(plaintextCaptor.capture());
        String savedCipher = authBootstrapStateMapper.selectState().getBootstrapTokenCipher();
        assertNotNull(savedCipher);
        assertEquals(plaintextCaptor.getValue(), credentialCipher.decryptForBootstrap(savedCipher));
    }

    /** 在同一事务中执行生产方法，开启屏障只负责同时释放，不承担业务同步。 */
    private void runEnsureTokenReady(
            BootstrapTokenServiceImpl service, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        await(start);
        transactionTemplate.executeWithoutResult(status -> service.ensureTokenReady());
    }

    /** 并发测试使用有界等待，超时直接给出启动顺序未成立的诊断。 */
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发启动屏障超时");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发启动测试被中断", exception);
        }
    }

    /** 验证 admin_initialized=1 时令牌消费被守卫拒绝，密文保持原样。 */
    @Test
    void consumeShouldGuardAgainstInitializedRow() {
        assertEquals(1, authBootstrapStateMapper.saveBootstrapToken(SAMPLE_CIPHER, LocalDateTime.now()));
        jdbcTemplate.update("UPDATE auth_bootstrap_state SET admin_initialized = 1 WHERE id = 1");

        assertEquals(0, authBootstrapStateMapper.consumeBootstrapToken(LocalDateTime.now()));
        assertEquals(SAMPLE_CIPHER, authBootstrapStateMapper.selectState().getBootstrapTokenCipher());
        // 附带验证补齐新列后的行锁查询在 MySQL 方言下可正常执行。
        assertNotNull(authBootstrapStateMapper.selectForUpdate());
    }

    /**
     * 隔离库守卫：仅允许本机回环地址 + 名称含 validation 的隔离库，
     * 防止误将验证负载指向开发/生产库（与既有 IT 守卫口径一致）。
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
