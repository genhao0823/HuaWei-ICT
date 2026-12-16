package cloide.server.module.ai.model;

import java.time.LocalDateTime;

/** 健康报告离线服务器清单投影，仅包含白名单字段。 */
public class OfflineServerRow {

    private Long serverId;
    private String serverName;
    private String agentStatus;
    private LocalDateTime lastHeartbeatAt;

    public Long getServerId() { return serverId; }
    public void setServerId(Long value) { serverId = value; }

    public String getServerName() { return serverName; }
    public void setServerName(String value) { serverName = value; }

    public String getAgentStatus() { return agentStatus; }
    public void setAgentStatus(String value) { agentStatus = value; }

    public LocalDateTime getLastHeartbeatAt() { return lastHeartbeatAt; }
    public void setLastHeartbeatAt(LocalDateTime value) { lastHeartbeatAt = value; }
}
