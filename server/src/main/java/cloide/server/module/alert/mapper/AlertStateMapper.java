package cloide.server.module.alert.mapper;

import cloide.server.module.alert.entity.AlertStateEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 告警状态 Mapper，维护每条规则在每台服务器上的当前越界状态。
 *
 * <p>乐观锁通过 SQL WHERE version = #{version} 手动处理，
 * 不使用 MyBatis-Plus 的 @Version 注解，因为项目使用 XML Mapper。</p>
 */
@Mapper
public interface AlertStateMapper {

    /**
     * 一次查询某服务器的全部状态行（S2 性能优化：按 server 批量查状态，
     * 消除每条规则一次 SQL 往返；全局规则的状态行同样按上报 server 落库，一并覆盖）。
     */
    List<AlertStateEntity> selectByServerId(@Param("serverId") Long serverId);

    /**
     * 查询某条规则的全部状态行（活跃告警与逃逸窗口计数行），按 id 升序。
     * 锁定读（FOR UPDATE）：读最新已提交的版本号并锁住这些行直到事务结束，
     * 只在收口规则的调用方事务里使用。
     */
    List<AlertStateEntity> selectByRuleId(@Param("ruleId") Long ruleId);

    /**
     * 对账用（后端审计 #17）：规则已不存在、已软删或已停用，却仍留着状态行的，
     * 按 id 升序最多取 limit 条。
     */
    List<AlertStateEntity> selectStatesOfInactiveRules(@Param("limit") int limit);

    /** 插入新状态行，回写主键。 */
    int insertState(@Param("state") AlertStateEntity state);

    /** 计数递增（逃逸窗口）：连续越界 +1，未触发阶段。 */
    int incrementBreachCount(@Param("id") Long id, @Param("lastTriggeredAt") LocalDateTime lastTriggeredAt,
            @Param("version") int version);

    /** 计数达到 confirm_count，把状态行升级为活跃并绑定告警记录。 */
    int activateOnBreachThreshold(@Param("id") Long id, @Param("alertRecordId") Long alertRecordId,
            @Param("lastTriggeredAt") LocalDateTime lastTriggeredAt, @Param("version") int version);

    /** 更新状态为活跃，设置 alert_record_id 和 last_triggered_at，version + 1。 */
    int updateStateActive(@Param("id") Long id, @Param("alertRecordId") Long alertRecordId,
            @Param("lastTriggeredAt") LocalDateTime lastTriggeredAt, @Param("version") int version);

    /**
     * 恢复后删除状态行（乐观锁防误删）。
     *
     * <p>状态机约定恢复后的 state 为 null（见 {@code AlertStateMachine} javadoc），
     * 因此恢复语义是删除行而非置 active=0，否则恢复后再次越界无法重新触发。</p>
     */
    int deleteState(@Param("id") Long id, @Param("version") int version);
}
