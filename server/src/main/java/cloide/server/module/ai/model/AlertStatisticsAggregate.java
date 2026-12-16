package cloide.server.module.ai.model;

/** 健康报告窗口内告警计数聚合投影。 */
public class AlertStatisticsAggregate {

    private long totalTriggered;
    private long criticalCount;
    private long warningCount;
    private long resolvedCount;

    public long getTotalTriggered() { return totalTriggered; }
    public void setTotalTriggered(long value) { totalTriggered = value; }

    public long getCriticalCount() { return criticalCount; }
    public void setCriticalCount(long value) { criticalCount = value; }

    public long getWarningCount() { return warningCount; }
    public void setWarningCount(long value) { warningCount = value; }

    public long getResolvedCount() { return resolvedCount; }
    public void setResolvedCount(long value) { resolvedCount = value; }
}
