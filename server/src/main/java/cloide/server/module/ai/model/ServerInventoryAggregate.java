package cloide.server.module.ai.model;

/** 健康报告服务器清单聚合投影，与 SQL 别名按驼峰规则直映射。 */
public class ServerInventoryAggregate {

    private long totalCount;
    private long onlineCount;

    public long getTotalCount() { return totalCount; }
    public void setTotalCount(long value) { totalCount = value; }

    public long getOnlineCount() { return onlineCount; }
    public void setOnlineCount(long value) { onlineCount = value; }
}
