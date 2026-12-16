package cloide.server.module.ai.model;

/** 健康报告 Top 告警服务器清单投影，仅包含白名单字段。 */
public class TopAlertServerRow {

    private Long serverId;
    private String serverName;
    private long alertCount;
    private long criticalCount;

    public Long getServerId() { return serverId; }
    public void setServerId(Long value) { serverId = value; }

    public String getServerName() { return serverName; }
    public void setServerName(String value) { serverName = value; }

    public long getAlertCount() { return alertCount; }
    public void setAlertCount(long value) { alertCount = value; }

    public long getCriticalCount() { return criticalCount; }
    public void setCriticalCount(long value) { criticalCount = value; }
}
