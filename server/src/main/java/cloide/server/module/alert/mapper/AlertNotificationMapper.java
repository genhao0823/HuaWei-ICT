package cloide.server.module.alert.mapper;

import cloide.server.module.alert.entity.AlertNotificationEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 告警通知投递记录 Mapper，支撑退避重试。
 */
@Mapper
public interface AlertNotificationMapper {

    /** 插入待发送通知，回写主键。 */
    int insert(@Param("entity") AlertNotificationEntity entity);

    /** 查询到期待重试的 pending 通知（next_attempt_at 为空或已到期），按到期时间升序。 */
    List<AlertNotificationEntity> selectPendingForRetry(@Param("now") LocalDateTime now,
            @Param("limit") int limit);

    /**
     * 首试原子抢占：仅 attempts=0 的 pending 行可抢占，置 attempts=1 并把下次尝试时间
     * 推后到租约到期，避免排队超时后首次发送与重试调度重复外发。
     *
     * @return 1 表示抢占成功；0 表示已被其他线程/调度器抢占或已终态
     */
    int claimFirstAttempt(@Param("id") Long id, @Param("leaseUntil") LocalDateTime leaseUntil);

    /**
     * 重试原子抢占：仅 attempts 等于调度时读到的期望值、pending 且已到期的行可抢占，
     * 置 attempts+1 并续约，避免多实例/并发线程对同一行重复外发。
     *
     * @return 1 表示抢占成功；0 表示已被其他线程/实例抢占或已完成
     */
    int claimForRetry(@Param("id") Long id, @Param("expectedAttempts") int expectedAttempts,
            @Param("now") LocalDateTime now, @Param("leaseUntil") LocalDateTime leaseUntil);

    /** 记录一次发送结果；仅 pending 行可更新，防止过期线程覆盖已终态的 sent/failed。 */
    int markAttempt(@Param("id") Long id, @Param("status") String status,
            @Param("attempts") Integer attempts, @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
            @Param("lastError") String lastError);

    /** 查询某告警记录的全部通知投递记录（按渠道/ID 升序）。 */
    List<AlertNotificationEntity> selectByRecordId(@Param("recordId") Long recordId);
}
