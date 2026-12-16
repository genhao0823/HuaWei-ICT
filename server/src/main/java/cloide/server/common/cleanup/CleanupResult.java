package cloide.server.common.cleanup;

import java.time.LocalDateTime;

/**
 * 一轮批量清理的统计结果，由 {@link BatchCleanupExecutor} 产出。
 *
 * @param cutoffTime 过期边界，严格早于该时间才删除
 * @param batchCount 本轮执行的批次数
 * @param deletedRows 本轮删除的总行数
 * @param durationMs 本轮耗时（毫秒）
 * @param truncated 是否达到单轮批次上限且最后一批删满，提示可能仍有待清理数据
 */
public record CleanupResult(LocalDateTime cutoffTime, int batchCount, int deletedRows, long durationMs,
        boolean truncated) {

    /** 保留原有四参构造器；旧调用方未提供截断信息时按未截断处理。 */
    public CleanupResult(LocalDateTime cutoffTime, int batchCount, int deletedRows, long durationMs) {
        this(cutoffTime, batchCount, deletedRows, durationMs, false);
    }
}
