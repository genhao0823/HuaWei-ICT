package cloide.server.module.terminal.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.auth.service.UserService;
import cloide.server.module.server.service.ServerService;
import cloide.server.module.terminal.entity.TerminalSessionEntity;
import cloide.server.module.terminal.mapper.TerminalSessionMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * 终端会话真实 SQL/H2 回归（后端审计 U08、U09、U13）：加载生产 Mapper XML 与 Spring 异常翻译，
 * 验证打开失败收口、已有操作者配额、跨服务器幂等以及并发撞唯一键收敛。
 */
class TerminalSessionServiceMybatisTests {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-26T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    private PooledDataSource dataSource;
    private TerminalSessionMapper delegateMapper;
    private UserService userService;
    private ServerService serverService;
    private AppProperties properties;

    /** 每个用例重建独立 H2 表并初始化真实 Mapper 代理与授权替身。 */
    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:terminal_session_service;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS terminal_sessions");
            statement.execute("""
                    CREATE TABLE terminal_sessions (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        session_id VARCHAR(36) NOT NULL,
                        open_message_id VARCHAR(36) NOT NULL,
                        server_id BIGINT NOT NULL,
                        user_id BIGINT NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        shell_identifier VARCHAR(64),
                        close_reason VARCHAR(128),
                        opened_at TIMESTAMP,
                        closed_at TIMESTAMP,
                        last_activity_at TIMESTAMP NOT NULL,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
                        UNIQUE (session_id),
                        UNIQUE (user_id, open_message_id)
                    )
                    """);
        }
        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setMapperLocations(new PathMatchingResourcePatternResolver()
                .getResources("classpath:mapper/terminal/TerminalSessionMapper.xml"));
        factoryBean.afterPropertiesSet();
        delegateMapper = new SqlSessionTemplate(factoryBean.getObject()).getMapper(TerminalSessionMapper.class);
        userService = mock(UserService.class);
        serverService = mock(ServerService.class);
        when(userService.isApprovedUser(anyLong())).thenReturn(true);
        when(serverService.existsActive(anyLong())).thenReturn(true);
        when(serverService.isAgentOnline(anyLong())).thenReturn(true);
        properties = new AppProperties();
    }

    /** 关闭测试库并释放连接池。 */
    @AfterEach
    void tearDown() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
        dataSource.forceCloseAll();
    }

    /** 打开期失败关闭真实 opening 行，原因截断到 128 字符，空值回退固定原因，已打开行不受影响。 */
    @Test
    void closeOpeningSessionOnErrorShouldUpdateOpeningRowOnly() {
        insertOpening("opening-1", UUID.randomUUID().toString(), 1L, 2L);
        insertOpening("open-1", UUID.randomUUID().toString(), 2L, 2L);
        TerminalSessionService service = newService(delegateMapper);
        service.markOpened("open-1", "bash");

        assertTrue(service.closeOpeningSessionOnError("opening-1", "r".repeat(200)));

        TerminalSessionEntity closed = delegateMapper.selectBySessionId("opening-1");
        assertEquals("error", closed.getStatus());
        assertEquals("r".repeat(128), closed.getCloseReason());
        assertEquals(NOW, closed.getClosedAt());
        assertEquals(NOW, closed.getLastActivityAt());
        assertFalse(service.closeOpeningSessionOnError("opening-1", "again"));

        assertFalse(service.closeOpeningSessionOnError("open-1", "error_40903"));
        TerminalSessionEntity opened = delegateMapper.selectBySessionId("open-1");
        assertEquals("open", opened.getStatus());
        assertEquals(null, opened.getCloseReason());

        insertOpening("opening-blank", UUID.randomUUID().toString(), 3L, 2L);
        assertTrue(service.closeOpeningSessionOnError("opening-blank", "  "));
        assertEquals("agent_open_error", delegateMapper.selectBySessionId("opening-blank").getCloseReason());
    }

    /** 同一 open 消息换服务器在预检查阶段返回状态冲突，不返回旧服务器会话。 */
    @Test
    void openSessionSameMessageOnDifferentServerShouldConflict() throws Exception {
        String messageId = UUID.randomUUID().toString();
        insertOpening("session-a", messageId, 1L, 2L);
        TerminalSessionService service = newService(delegateMapper);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.openSession(1L, 3L, messageId));

        assertEquals(ErrorCode.TERMINAL_SESSION_STATE_CONFLICT, exception.getErrorCode());
        assertEquals(1L, countRows("SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND open_message_id = ?",
                messageId));
        assertEquals(2L, delegateMapper.selectBySessionId("session-a").getServerId());
    }

    /** 同一 open 消息同服务器幂等返回原会话，不新增行。 */
    @Test
    void openSessionSameMessageOnSameServerShouldReturnExisting() throws Exception {
        String messageId = UUID.randomUUID().toString();
        insertOpening("session-existing", messageId, 1L, 2L);
        TerminalSessionService service = newService(delegateMapper);

        TerminalSessionEntity returned = service.openSession(1L, 2L, messageId);

        assertEquals("session-existing", returned.getSessionId());
        assertEquals(1L, countRows("SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND open_message_id = ?",
                messageId));
    }

    /** 两个服务实例并发提交同用户同 open 消息时，撞唯一键的一方回查并幂等收敛为同一会话。 */
    @Test
    void concurrentOpenSameMessageShouldConvergeToOneSession() throws Exception {
        String messageId = UUID.randomUUID().toString();
        CountDownLatch bothSelected = new CountDownLatch(2);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicInteger initialSelects = new AtomicInteger();
        TerminalSessionMapper barrierMapper = new DelegatingMapper(delegateMapper) {
            @Override
            public TerminalSessionEntity selectByUserIdAndOpenMessageId(Long userId, String openMessageId) {
                TerminalSessionEntity existing = super.selectByUserIdAndOpenMessageId(userId, openMessageId);
                if (initialSelects.incrementAndGet() <= 2) {
                    bothSelected.countDown();
                    await(proceed);
                }
                return existing;
            }
        };
        TerminalSessionService first = newService(barrierMapper);
        TerminalSessionService second = newService(barrierMapper);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        TerminalSessionEntity firstResult;
        TerminalSessionEntity secondResult;
        try {
            Future<TerminalSessionEntity> firstFuture = executor.submit(
                    () -> first.openSession(1L, 2L, messageId));
            Future<TerminalSessionEntity> secondFuture = executor.submit(
                    () -> second.openSession(1L, 2L, messageId));
            assertTrue(bothSelected.await(5, TimeUnit.SECONDS));
            proceed.countDown();
            firstResult = firstFuture.get(5, TimeUnit.SECONDS);
            secondResult = secondFuture.get(5, TimeUnit.SECONDS);
        } finally {
            proceed.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }

        assertNotNull(firstResult);
        assertNotNull(secondResult);
        assertEquals(firstResult.getSessionId(), secondResult.getSessionId());
        assertEquals(1L, countRows("SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND open_message_id = ?",
                messageId));
    }

    /** 并发窗口内唯一键冲突且回查发现会话属于另一台服务器时返回状态冲突，不暴露 500。 */
    @Test
    void duplicateKeyOnDifferentServerShouldReturnConflict() throws Exception {
        String messageId = UUID.randomUUID().toString();
        insertOpening("session-existing", messageId, 1L, 2L);
        TerminalSessionMapper staleSelectMapper = new DelegatingMapper(delegateMapper) {
            @Override
            public TerminalSessionEntity selectByUserIdAndOpenMessageId(Long userId, String openMessageId) {
                // 模拟 REPEATABLE READ 旧快照：普通读看不到并发赢家已提交的行。
                return null;
            }
        };
        TerminalSessionService service = newService(staleSelectMapper);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.openSession(1L, 3L, messageId));

        assertEquals(ErrorCode.TERMINAL_SESSION_STATE_CONFLICT, exception.getErrorCode());
        assertEquals(1L, countRows("SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND open_message_id = ?",
                messageId));
        assertEquals(2L, delegateMapper.selectBySessionId("session-existing").getServerId());
    }

    /** 唯一键冲突后的回查必须走 FOR UPDATE 当前读，旧快照普通读为 null 时仍能幂等收敛。 */
    @Test
    void duplicateKeyOnSameServerShouldConvergeViaForUpdateCurrentRead() throws Exception {
        String messageId = UUID.randomUUID().toString();
        insertOpening("session-existing", messageId, 1L, 2L);
        TerminalSessionMapper staleSelectMapper = new DelegatingMapper(delegateMapper) {
            @Override
            public TerminalSessionEntity selectByUserIdAndOpenMessageId(Long userId, String openMessageId) {
                // 先让预检查与普通读都返回旧快照 null，唯一键冲突后只能依赖 FOR UPDATE 当前读。
                return null;
            }
        };
        TerminalSessionService service = newService(staleSelectMapper);

        TerminalSessionEntity returned = service.openSession(1L, 2L, messageId);

        assertEquals("session-existing", returned.getSessionId());
        assertEquals(1L, countRows("SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND open_message_id = ?",
                messageId));
    }

    /** 已有活跃会话的操作者在达到操作用户数上限时仍可开第二个会话。 */
    @Test
    void existingOperatorShouldOpenAdditionalSessionWhenOperatingUserLimitReached() throws Exception {
        properties.getTerminal().setMaxOperatingUsers(1);
        insertOpening("session-first", UUID.randomUUID().toString(), 1L, 2L);
        TerminalSessionService service = newService(delegateMapper);

        TerminalSessionEntity created = service.openSession(1L, 2L, UUID.randomUUID().toString());

        assertEquals(2L, created.getServerId());
        assertEquals(2L, countRows(
                "SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 1 AND status IN ('opening', 'open')"));
    }

    /** 新操作者在达到操作用户数上限时仍被拒绝。 */
    @Test
    void newOperatorShouldBeRejectedWhenOperatingUserLimitReached() throws Exception {
        properties.getTerminal().setMaxOperatingUsers(1);
        insertOpening("session-first", UUID.randomUUID().toString(), 1L, 2L);
        TerminalSessionService service = newService(delegateMapper);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.openSession(2L, 2L, UUID.randomUUID().toString()));

        assertEquals(ErrorCode.TERMINAL_SESSION_LIMIT_REACHED, exception.getErrorCode());
        assertEquals(0L, countRows(
                "SELECT COUNT(*) FROM terminal_sessions WHERE user_id = 2 AND status IN ('opening', 'open')"));
    }

    private TerminalSessionService newService(TerminalSessionMapper mapper) {
        return new TerminalSessionServiceImpl(mapper, userService, serverService, properties, CLOCK);
    }

    private void insertOpening(String sessionId, String openMessageId, Long userId, Long serverId) {
        TerminalSessionEntity entity = new TerminalSessionEntity();
        entity.setSessionId(sessionId);
        entity.setOpenMessageId(openMessageId);
        entity.setServerId(serverId);
        entity.setUserId(userId);
        entity.setStatus("opening");
        entity.setLastActivityAt(NOW);
        assertEquals(1, delegateMapper.insertSession(entity));
    }

    private long countRows(String sql, Object... args) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("terminal SQL regression test timed out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("terminal SQL regression test interrupted", exception);
        }
    }

    /** 委托真实 Mapper 代理，仅用于在并发用例里控制事件顺序。 */
    private static class DelegatingMapper implements TerminalSessionMapper {
        private final TerminalSessionMapper delegate;

        DelegatingMapper(TerminalSessionMapper delegate) {
            this.delegate = delegate;
        }

        @Override
        public int insertSession(TerminalSessionEntity session) {
            return delegate.insertSession(session);
        }

        @Override
        public TerminalSessionEntity selectBySessionId(String sessionId) {
            return delegate.selectBySessionId(sessionId);
        }

        @Override
        public TerminalSessionEntity selectByUserIdAndOpenMessageId(Long userId, String openMessageId) {
            return delegate.selectByUserIdAndOpenMessageId(userId, openMessageId);
        }

        @Override
        public TerminalSessionEntity selectByUserIdAndOpenMessageIdForUpdate(Long userId, String openMessageId) {
            return delegate.selectByUserIdAndOpenMessageIdForUpdate(userId, openMessageId);
        }

        @Override
        public List<TerminalSessionEntity> selectActiveByServerId(Long serverId) {
            return delegate.selectActiveByServerId(serverId);
        }

        @Override
        public List<TerminalSessionEntity> selectActiveByUserId(Long userId) {
            return delegate.selectActiveByUserId(userId);
        }

        @Override
        public List<TerminalSessionEntity> selectAllActive() {
            return delegate.selectAllActive();
        }

        @Override
        public int countActiveUsers() {
            return delegate.countActiveUsers();
        }

        @Override
        public int markOpened(String sessionId, String shellIdentifier, LocalDateTime openedAt) {
            return delegate.markOpened(sessionId, shellIdentifier, openedAt);
        }

        @Override
        public int closeSession(String sessionId, String status, String closeReason, LocalDateTime closedAt) {
            return delegate.closeSession(sessionId, status, closeReason, closedAt);
        }

        @Override
        public int closeOpeningSession(String sessionId, String status, String closeReason, LocalDateTime closedAt) {
            return delegate.closeOpeningSession(sessionId, status, closeReason, closedAt);
        }

        @Override
        public int updateLastActivity(String sessionId, LocalDateTime lastActivityAt) {
            return delegate.updateLastActivity(sessionId, lastActivityAt);
        }
    }
}
