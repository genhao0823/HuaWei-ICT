-- Agent Token 生命周期审计。只记录节点、动作、操作者和 UTC 时间，
-- 不保存明文 Token、Token 摘要、宽限截止或请求内容。
CREATE TABLE agent_token_audit_events (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    event_id CHAR(36) NOT NULL COMMENT '审计事件 UUID',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '节点服务器 ID',
    action VARCHAR(16) NOT NULL COMMENT 'register、rotate 或 revoke',
    actor_id BIGINT NOT NULL COMMENT '平台操作人；节点邀请兑换等系统动作记 0',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 动作完成时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_token_audit_event (event_id),
    KEY idx_agent_token_audit_server (server_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent Token 生命周期审计，不含 Token 或摘要';
