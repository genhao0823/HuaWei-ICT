package cloide.server.module.alert.service;

import cloide.server.module.metrics.vo.MetricsLatestVo;

/**
 * 告警评估契约：对一次指标快照执行该服务器全部匹配规则的状态迁移与记录生成。
 *
 * <p>事务边界由调用方管理：消息消费者（MVP-11）在消费事务内调用，
 * 保证评估结果与消费幂等记录同事务提交。</p>
 */
public interface AlertEvaluationService {

    /** 对指标快照执行全部匹配规则的告警评估。 */
    void evaluate(MetricsLatestVo metrics);

    /**
     * 收口某条规则遗留的全部状态行（后端审计 #17）：绑定了告警记录的按恢复处理
     * （记录置为已恢复、删状态行、发恢复事件），逃逸窗口计数行直接删除。
     * 规则被删除或停用时由规则服务在同一事务内调用。
     */
    void resolveStatesForRule(Long ruleId);

    /**
     * 对账：规则已不存在、已软删或已停用，却仍留着状态行的，逐条收口。
     * 处理存量孤儿，以及「评估事务已读到规则启用、删除事务收口之后评估又插入状态行」的并发窗口。
     *
     * @param limit 本轮最多处理的状态行数
     * @return 实际收口的状态行数
     */
    int reconcileStatesOfInactiveRules(int limit);
}
