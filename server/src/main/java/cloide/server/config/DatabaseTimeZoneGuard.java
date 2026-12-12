package cloide.server.config;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 数据库时区自检（后端审计 #09）：会话时区和 JDBC 驱动的连接时区都必须是 UTC。
 *
 * <p>应用一律按 UTC 时间字面量读写 DATETIME。由数据库生成的时间（列默认值 CURRENT_TIMESTAMP、
 * ON UPDATE CURRENT_TIMESTAMP、SQL 里的 NOW()）取决于会话时区；按时刻写参数的代码
 * （{@code Timestamp.from(instant)}）取决于驱动的连接时区。两者不是 UTC 时，同一条记录里
 * 就会出现相差 8 小时的时间，超时扫描也会晚 8 小时才生效。</p>
 *
 * <p>三项查询都返回整数秒：会话时间相对 UTC 的偏差、数据库当前的 UTC 纪元秒、把一个已知的
 * UTC 时刻经驱动写到数据库后再读回的偏差。</p>
 */
public final class DatabaseTimeZoneGuard {

    /** 允许的偏差（秒）。正确配置下两项都是 0；任何非 UTC 时区的最小偏移是 15 分钟。 */
    static final long TOLERANCE_SECONDS = 60;

    private static final String SESSION_OFFSET_SQL = "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), NOW(6))";
    private static final String UTC_EPOCH_SQL = "SELECT UNIX_TIMESTAMP(UTC_TIMESTAMP(6))";
    private static final String DRIVER_OFFSET_SQL = "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), ?)";

    private DatabaseTimeZoneGuard() {
    }

    /**
     * 在给定连接池上执行自检，通过返回两项偏差，不通过抛 {@link IllegalStateException}。
     *
     * @param jdbcTemplate 要校验的连接池
     * @return 会话偏差与驱动偏差（秒），都在允许范围内
     */
    public static Verified verify(JdbcTemplate jdbcTemplate) {
        long sessionOffset = query(jdbcTemplate, SESSION_OFFSET_SQL);
        requireWithinTolerance(sessionOffset, "数据库会话时区不是 UTC（相差 %d 秒）。应用按 UTC 读写时间，"
                + "请确认数据源 URL 带 connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        // 不用应用时钟：取数据库自己的 UTC 时间，经驱动写成参数再读回，只反映驱动的时区换算。
        long utcEpochSecond = query(jdbcTemplate, UTC_EPOCH_SQL);
        long driverOffset = query(jdbcTemplate, DRIVER_OFFSET_SQL, Timestamp.from(Instant.ofEpochSecond(utcEpochSecond)));
        requireWithinTolerance(driverOffset, "JDBC 驱动的连接时区不是 UTC（相差 %d 秒）。"
                + "按时刻写入的时间会与数据库生成的时间不一致，请确认数据源 URL 带 connectionTimeZone=UTC");
        return new Verified(sessionOffset, driverOffset);
    }

    private static long query(JdbcTemplate jdbcTemplate, String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        if (value == null) {
            throw new IllegalStateException("无法读取数据库时间，数据库时区自检没有完成：" + sql);
        }
        return value;
    }

    private static void requireWithinTolerance(long offsetSeconds, String message) {
        if (Math.abs(offsetSeconds) > TOLERANCE_SECONDS) {
            throw new IllegalStateException(String.format(message, offsetSeconds));
        }
    }

    /** 自检结果：两项偏差（秒），都在允许范围内。 */
    public record Verified(long sessionOffsetSeconds, long driverOffsetSeconds) {
    }
}
