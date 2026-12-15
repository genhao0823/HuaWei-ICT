package cloide.server.module.terminal.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cloide.server.module.terminal.entity.TerminalSessionEntity;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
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

/**
 * 验证终端会话 XML Mapper 的条件关闭语义（后端审计 U08）。
 */
class TerminalSessionMapperMybatisTests {

    private static final LocalDateTime LAST_ACTIVITY = LocalDateTime.of(2026, 7, 26, 0, 0);
    private static final LocalDateTime CLOSED_AT = LocalDateTime.of(2026, 7, 26, 0, 5);

    private PooledDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;

    /** 每个用例重建独立的 H2 表，加载生产 Mapper XML。 */
    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:terminal_session_mapper;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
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
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(TerminalSessionMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/terminal/TerminalSessionMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/terminal/TerminalSessionMapper.xml", configuration.getSqlFragments()).parse();
        }
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    /** 关闭测试库并释放连接池。 */
    @AfterEach
    void tearDown() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
        dataSource.forceCloseAll();
    }

    /** opening 会话可被原子关闭为 error，并同步写入关闭时间和最近活动时间。 */
    @Test
    void closeOpeningSessionShouldCloseOpeningRowWithReasonAndTimestamps() {
        insertOpening("session-opening", "message-opening", 1L);
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            TerminalSessionMapper mapper = session.getMapper(TerminalSessionMapper.class);

            assertEquals(1, mapper.closeOpeningSession("session-opening", "error", "agent_open_error", CLOSED_AT));

            TerminalSessionEntity closed = mapper.selectBySessionId("session-opening");
            assertEquals("error", closed.getStatus());
            assertEquals("agent_open_error", closed.getCloseReason());
            assertEquals(CLOSED_AT, closed.getClosedAt());
            assertEquals(CLOSED_AT, closed.getLastActivityAt());

            assertEquals(0, mapper.closeOpeningSession("session-opening", "error", "second_reason", CLOSED_AT.plusMinutes(1)));
            TerminalSessionEntity unchanged = mapper.selectBySessionId("session-opening");
            assertEquals("agent_open_error", unchanged.getCloseReason());
            assertEquals(CLOSED_AT, unchanged.getClosedAt());
        }
    }

    /** 已打开会话不受 opening 条件更新影响，保留 open 状态和空关闭字段。 */
    @Test
    void closeOpeningSessionShouldNotTouchOpenedRow() {
        insertOpening("session-open", "message-open", 1L);
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            TerminalSessionMapper mapper = session.getMapper(TerminalSessionMapper.class);
            assertEquals(1, mapper.markOpened("session-open", "bash", CLOSED_AT));

            assertEquals(0, mapper.closeOpeningSession("session-open", "error", "agent_open_error", CLOSED_AT.plusMinutes(1)));

            TerminalSessionEntity opened = mapper.selectBySessionId("session-open");
            assertEquals("open", opened.getStatus());
            assertNull(opened.getCloseReason());
            assertNull(opened.getClosedAt());
        }
    }

    /** 唯一键冲突后的当前读查询应返回对应会话并支持事务内锁定读。 */
    @Test
    void selectByUserIdAndOpenMessageIdForUpdateShouldReturnMatchingRow() {
        insertOpening("session-idempotent", "message-idempotent", 1L);
        try (SqlSession session = sqlSessionFactory.openSession(false)) {
            TerminalSessionMapper mapper = session.getMapper(TerminalSessionMapper.class);

            TerminalSessionEntity row = mapper.selectByUserIdAndOpenMessageIdForUpdate(1L, "message-idempotent");

            assertEquals("session-idempotent", row.getSessionId());
            assertEquals(2L, row.getServerId());
            assertEquals("opening", row.getStatus());
            session.commit();
        }
    }

    private void insertOpening(String sessionId, String openMessageId, Long userId) {
        TerminalSessionEntity entity = new TerminalSessionEntity();
        entity.setSessionId(sessionId);
        entity.setOpenMessageId(openMessageId);
        entity.setServerId(2L);
        entity.setUserId(userId);
        entity.setStatus("opening");
        entity.setLastActivityAt(LAST_ACTIVITY);
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertEquals(1, session.getMapper(TerminalSessionMapper.class).insertSession(entity));
        }
    }
}
