package cloide.server.module.alert.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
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
 * 验证告警记录分批清理的边界和分批语义（按 triggered_at 业务时间清理）。
 */
class AlertRecordCleanupMapperMybatisTests {

    private PooledDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:alert_record_cleanup;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS alert_states");
            statement.execute("DROP TABLE IF EXISTS alert_records");
            statement.execute("""
                    CREATE TABLE alert_records (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        server_id BIGINT NOT NULL,
                        status VARCHAR(20) NOT NULL DEFAULT 'unread',
                        triggered_at TIMESTAMP
                    )
                    """);
            // 清理会跳过仍被状态行引用的记录，所以需要一张最小的 alert_states 表。
            statement.execute("""
                    CREATE TABLE alert_states (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        alert_record_id BIGINT
                    )
                    """);
        }
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(AlertRecordCleanupMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/alert/AlertRecordCleanupMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/alert/AlertRecordCleanupMapper.xml", configuration.getSqlFragments()).parse();
        }
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    /** 验证只删除严格早于 cutoff 的记录，边界行保留。 */
    @Test
    void cleanupShouldDeleteOnlyRowsTriggeredBeforeCutoff() throws Exception {
        LocalDateTime cutoff = LocalDateTime.of(2026, 8, 1, 0, 0);
        insert("oldest", cutoff.minusDays(2));
        insert("boundary", cutoff);

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertEquals(1, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 10));
            assertEquals(1, countRows());
            assertEquals(0, countByServerId(1L));
            assertEquals(1, countByServerId(2L));
        }
    }

    /** 验证分批删除时每批最多删除 batchSize 行。 */
    @Test
    void cleanupShouldDeleteAtMostBatchSizeRowsPerBatch() throws Exception {
        LocalDateTime cutoff = LocalDateTime.of(2026, 8, 1, 0, 0);
        insert("one", cutoff.minusDays(1));
        insert("two", cutoff.minusDays(1));
        insert("three", cutoff.minusDays(1));

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertEquals(2, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 2));
            assertEquals(1, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 2));
            assertEquals(0, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 2));
            assertEquals(0, countRows());
        }
    }

    /** 活跃告警的记录即使超过保留期也不能删：状态行还引用着它，删掉后该规则在这台服务器上永久静默。 */
    @Test
    void cleanupShouldKeepRecordsReferencedByActiveState() throws Exception {
        LocalDateTime cutoff = LocalDateTime.of(2026, 8, 1, 0, 0);
        long activeId = insertUnresolved(cutoff.minusDays(100));
        referenceByState(activeId);

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertEquals(0, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 10));
        }
        assertEquals(List.of(activeId), remainingIds());
    }

    /** 没有状态行引用的未恢复记录是孤儿，超过保留期后照常清理，被引用的记录不占批次额度。 */
    @Test
    void cleanupShouldDeleteOrphanUnresolvedRecords() throws Exception {
        LocalDateTime cutoff = LocalDateTime.of(2026, 8, 1, 0, 0);
        long activeId = insertUnresolved(cutoff.minusDays(100));
        referenceByState(activeId);
        insertUnresolved(cutoff.minusDays(100));

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertEquals(1, session.getMapper(AlertRecordCleanupMapper.class).deleteExpiredBatch(cutoff, 1));
        }
        assertEquals(List.of(activeId), remainingIds());
    }

    /** 插入一条未恢复的记录并返回其 id。 */
    private long insertUnresolved(LocalDateTime triggeredAt) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "INSERT INTO alert_records(server_id, status, triggered_at) VALUES (1, 'unread', ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setObject(1, triggeredAt);
            statement.executeUpdate();
            try (var keys = statement.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    /** 让一条状态行引用给定记录，等同该规则在这台服务器上仍处于告警中。 */
    private void referenceByState(long recordId) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "INSERT INTO alert_states(alert_record_id) VALUES (?)")) {
            statement.setLong(1, recordId);
            statement.executeUpdate();
        }
    }

    private List<Long> remainingIds() throws Exception {
        List<Long> ids = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var result = statement.executeQuery("SELECT id FROM alert_records ORDER BY id")) {
            while (result.next()) {
                ids.add(result.getLong(1));
            }
        }
        return ids;
    }

    private void insert(String tag, LocalDateTime triggeredAt) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "INSERT INTO alert_records(server_id, triggered_at) VALUES (?, ?)")) {
            statement.setLong(1, "oldest".equals(tag) || "one".equals(tag) ? 1L : 2L);
            statement.setObject(2, triggeredAt);
            statement.executeUpdate();
        }
    }

    private int countRows() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var result = statement.executeQuery("SELECT COUNT(*) FROM alert_records")) {
            result.next();
            return result.getInt(1);
        }
    }

    private int countByServerId(long serverId) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM alert_records WHERE server_id = ?")) {
            statement.setLong(1, serverId);
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }
}
