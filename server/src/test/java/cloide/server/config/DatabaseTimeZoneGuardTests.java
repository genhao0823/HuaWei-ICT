package cloide.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 数据库时区自检（后端审计 #09）：会话时区和驱动连接时区都必须是 UTC，否则抛异常让应用拒绝启动。
 * 这里用替身 JdbcTemplate 驱动三项查询的返回值；真实 MySQL 上的行为见
 * {@code DatabaseTimeZoneMySqlValidationIT}。
 */
class DatabaseTimeZoneGuardTests {

    /** 2025-01-01T00:00:00Z。 */
    private static final long UTC_EPOCH_SECOND = 1735689600L;
    private static final String SESSION_SQL = "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), NOW(6))";
    private static final String EPOCH_SQL = "SELECT UNIX_TIMESTAMP(UTC_TIMESTAMP(6))";
    private static final String DRIVER_SQL = "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), ?)";

    @Test
    void utcSessionAndUtcDriverPass() {
        JdbcTemplate jdbcTemplate = probe(0L, UTC_EPOCH_SECOND, 0L);

        DatabaseTimeZoneGuard.Verified verified = DatabaseTimeZoneGuard.verify(jdbcTemplate);

        assertEquals(new DatabaseTimeZoneGuard.Verified(0L, 0L), verified);
        // 驱动那一项用数据库自己的 UTC 时间回写，不依赖应用时钟。
        verify(jdbcTemplate).queryForObject(DRIVER_SQL, Long.class, Timestamp.from(Instant.ofEpochSecond(UTC_EPOCH_SECOND)));
    }

    /** 会话时区不是 UTC：立刻拒绝，不再往下查。 */
    @Test
    void nonUtcSessionIsRejectedBeforeCheckingTheDriver() {
        JdbcTemplate jdbcTemplate = probe(28800L, UTC_EPOCH_SECOND, 0L);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(jdbcTemplate));

        assertTrue(failure.getMessage().contains("会话时区"), failure.getMessage());
        assertTrue(failure.getMessage().contains("28800"), failure.getMessage());
        verify(jdbcTemplate).queryForObject(eq(SESSION_SQL), eq(Long.class), any(Object[].class));
        verifyNoMoreInteractions(jdbcTemplate);
    }

    /** 会话是 UTC 但驱动的连接时区不是：按时刻写入的时间会偏，同样拒绝。 */
    @Test
    void nonUtcDriverIsRejected() {
        JdbcTemplate jdbcTemplate = probe(0L, UTC_EPOCH_SECOND, -28800L);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(jdbcTemplate));

        assertTrue(failure.getMessage().contains("连接时区"), failure.getMessage());
        assertTrue(failure.getMessage().contains("-28800"), failure.getMessage());
    }

    /** 偏差在容忍范围内通过：正确配置下是 0，截断和取时间的先后最多差一两秒。 */
    @ParameterizedTest
    @ValueSource(longs = {0, 1, -1, 60, -60})
    void smallOffsetsAreTolerated(long offset) {
        assertEquals(new DatabaseTimeZoneGuard.Verified(offset, offset),
                DatabaseTimeZoneGuard.verify(probe(offset, UTC_EPOCH_SECOND, offset)));
    }

    /** 超出容忍范围就拒绝；非 UTC 时区的最小偏移是 15 分钟。 */
    @ParameterizedTest
    @ValueSource(longs = {61, -61, 900, 28800, -28800})
    void offsetsBeyondToleranceAreRejected(long offset) {
        assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(probe(offset, UTC_EPOCH_SECOND, offset)));
    }

    /** 查询没有返回值时自检等于没做，不能当作通过。 */
    @Test
    void missingProbeValueIsRejected() {
        JdbcTemplate jdbcTemplate = probe(null, UTC_EPOCH_SECOND, 0L);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DatabaseTimeZoneGuard.verify(jdbcTemplate));

        assertTrue(failure.getMessage().contains("没有完成"), failure.getMessage());
    }

    /** 启动入口走应用连接池，并把自检结果登记为 Bean。 */
    @Test
    void startupBeanRunsTheGuardOnTheApplicationPool() {
        JdbcTemplate jdbcTemplate = probe(0L, UTC_EPOCH_SECOND, 0L);

        assertEquals(new DatabaseTimeZoneGuard.Verified(0L, 0L),
                new DatabaseTimeZoneConfig().databaseTimeZoneVerified(jdbcTemplate));

        InOrder order = inOrder(jdbcTemplate);
        order.verify(jdbcTemplate).queryForObject(eq(SESSION_SQL), eq(Long.class), any(Object[].class));
        order.verify(jdbcTemplate).queryForObject(eq(EPOCH_SQL), eq(Long.class), any(Object[].class));
        order.verify(jdbcTemplate).queryForObject(DRIVER_SQL, Long.class, Timestamp.from(Instant.ofEpochSecond(UTC_EPOCH_SECOND)));
        order.verifyNoMoreInteractions();
    }

    /** 三项查询依次返回给定值；null 表示查询没有返回行。 */
    private static JdbcTemplate probe(Long sessionOffset, Long utcEpochSecond, Long driverOffset) {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(sessionOffset, utcEpochSecond, driverOffset);
        return jdbcTemplate;
    }
}
