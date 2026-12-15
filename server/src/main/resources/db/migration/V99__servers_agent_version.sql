-- Agent 心跳上报的构建版本，用于滚动升级确认节点实际版本。
ALTER TABLE servers
    ADD COLUMN agent_version VARCHAR(64) NULL COMMENT '最近一次心跳上报的 Agent 构建版本' AFTER last_heartbeat_at;
