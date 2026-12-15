package cloide.server.module.alert.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.module.alert.entity.AlertNotificationEntity;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 验证告警通知投递 Mapper 的真实 SQL 状态机：V109 event_type 读写、首试/重试原子抢占互斥，
 * 以及 markAttempt 的状态守卫（后端审计 U02/U04）。
 */
class AlertNotificationMapperMybatisTests {

    private PooledDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_notification_mapper;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS alert_notifications");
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
        configuration.addMapper(AlertNotificationMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/alert/AlertNotificationMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/alert/AlertNotificationMapper.xml", configuration.getSqlFragments()).parse();
        }
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    /** V109：未显式提供 event_type 的老式插入使用默认 triggered，显式 resolved 可回读。 */
    @Test
    void eventTypeShouldDefaultToTriggeredAndRoundTripResolved() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO alert_notifications (alert_record_id, channel, status, attempts)"
                            + " VALUES (10, 'email', 'pending', 0)");
        }
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            AlertNotificationMapper mapper = session.getMapper(AlertNotificationMapper.class);
            AlertNotificationEntity defaulted = mapper.selectByRecordId(10L).get(0);
            assertEquals("triggered", defaulted.getEventType());

            AlertNotificationEntity resolved = newNotification(10L, "dingtalk", "resolved");
            assertEquals(1, mapper.insert(resolved));
            assertNotNull(resolved.getId());
            List<AlertNotificationEntity> rows = mapper.selectByRecordId(10L);
            assertEquals(2, rows.size());
            assertEquals("resolved", rows.get(1).getEventType());
            assertEquals("resolved", mapper.selectPendingForRetry(
                    LocalDateTime.now().plusDays(1), 10).get(1).getEventType());
        }
    }

    /** 首试抢占互斥：attempts=0 的 pending 行只能被一个线程抢占；成功抢占置 attempts=1 与租约。 */
    @Test
    void claimFirstAttemptShouldOnlyAllowOneConcurrentWinner() throws Exception {
        long id = insertPending(10L, "email", 0, LocalDateTime.now().minusSeconds(1));
        LocalDateTime lease = LocalDateTime.of(2026, 8, 6, 0, 0);

        List<Integer> results = runConcurrently(() -> {
            try (SqlSession session = sqlSessionFactory.openSession(true)) {
                return session.getMapper(AlertNotificationMapper.class).claimFirstAttempt(id, lease);
            }
        }, 2);

        assertEquals(1, results.stream().mapToInt(Integer::intValue).sum());
        AlertNotificationEntity loaded = load(id);
        assertEquals(1, loaded.getAttempts());
        assertEquals(lease, loaded.getNextAttemptAt());
        assertEquals("pending", loaded.getStatus());
    }

    /** 重试抢占互斥：必须匹配期望 attempts 且已到期；并发同期望值只有一个成功并递增 attempts。 */
    @Test
    void claimForRetryShouldOnlyAllowOneConcurrentWinner() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 8, 5, 12, 0);
        long id = insertPending(10L, "webhook", 1, now.minusSeconds(1));
        LocalDateTime lease = now.plusSeconds(60);

        List<Integer> results = runConcurrently(() -> {
            try (SqlSession session = sqlSessionFactory.openSession(true)) {
                return session.getMapper(AlertNotificationMapper.class)
                        .claimForRetry(id, 1, now, lease);
            }
        }, 2);

        assertEquals(1, results.stream().mapToInt(Integer::intValue).sum());
        AlertNotificationEntity loaded = load(id);
        assertEquals(2, loaded.getAttempts());
        assertEquals(lease, loaded.getNextAttemptAt());
    }

    /** 重试抢占校验期望 attempts 与到期时间；已终态或未到期的行不可抢占。 */
    @Test
    void claimForRetryShouldRespectExpectedAttemptsAndDueTime() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 8, 5, 12, 0);
        LocalDateTime lease = now.plusSeconds(60);
        long futureId = insertPending(10L, "email", 1, now.plusSeconds(60));
        long dueId = insertPending(11L, "email", 1, now.minusSeconds(1));

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            AlertNotificationMapper mapper = session.getMapper(AlertNotificationMapper.class);
            assertEquals(0, mapper.claimForRetry(futureId, 1, now, lease));
            assertEquals(0, mapper.claimForRetry(dueId, 0, now, lease));
            assertEquals(1, mapper.claimForRetry(dueId, 1, now, lease));
            assertEquals(0, mapper.claimForRetry(dueId, 1, now, lease));
        }
        assertEquals(2, load(dueId).getAttempts());
    }

    /** markAttempt 只允许更新 pending 行：已 sent 的行不会被迟到线程覆写回 pending/failed。 */
    @Test
    void markAttemptShouldNeverOverwriteTerminalRow() throws Exception {
        long id = insertPending(10L, "email", 0, LocalDateTime.now());
        LocalDateTime lease = LocalDateTime.of(2026, 8, 6, 0, 0);
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            AlertNotificationMapper mapper = session.getMapper(AlertNotificationMapper.class);
            assertEquals(1, mapper.claimFirstAttempt(id, lease));
            assertEquals(1, mapper.markAttempt(id, "sent", 1, null, null));
            assertEquals(0, mapper.markAttempt(id, "pending", 2, lease, "late failure"));
            assertEquals(0, mapper.markAttempt(id, "failed", 2, null, "late failure"));
        }
        AlertNotificationEntity loaded = load(id);
        assertEquals("sent", loaded.getStatus());
        assertEquals(1, loaded.getAttempts());
        assertNull(loaded.getLastError());
    }

    private AlertNotificationEntity newNotification(long recordId, String channel, String eventType) {
        AlertNotificationEntity entity = new AlertNotificationEntity();
        entity.setAlertRecordId(recordId);
        entity.setChannel(channel);
        entity.setEventType(eventType);
        entity.setStatus("pending");
        entity.setAttempts(0);
        entity.setNextAttemptAt(LocalDateTime.now());
        return entity;
    }

    private long insertPending(long recordId, String channel, int attempts, LocalDateTime nextAttemptAt)
            throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                    "INSERT INTO alert_notifications (alert_record_id, channel, event_type, status, attempts, next_attempt_at)"
                        + " VALUES (?, ?, 'triggered', 'pending', ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, recordId);
            statement.setString(2, channel);
            statement.setInt(3, attempts);
            statement.setObject(4, nextAttemptAt);
            statement.executeUpdate();
            try (var keys = statement.getGeneratedKeys()) {
                assertTrue(keys.next());
                return keys.getLong(1);
            }
        }
    }

    private AlertNotificationEntity load(long id) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "SELECT attempts, status, next_attempt_at, last_error FROM alert_notifications WHERE id = ?")) {
            statement.setLong(1, id);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                AlertNotificationEntity entity = new AlertNotificationEntity();
                entity.setId(id);
                entity.setAttempts(rows.getInt("attempts"));
                entity.setStatus(rows.getString("status"));
                entity.setNextAttemptAt(rows.getObject("next_attempt_at", LocalDateTime.class));
                entity.setLastError(rows.getString("last_error"));
                return entity;
            }
        }
    }

    private List<Integer> runConcurrently(Callable<Integer> call, int threads) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new java.util.ArrayList<>();
            for (int index = 0; index < threads; index++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return call.call();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<Integer> results = new java.util.ArrayList<>();
            for (Future<Integer> future : futures) {
                results.add(future.get(5, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}
