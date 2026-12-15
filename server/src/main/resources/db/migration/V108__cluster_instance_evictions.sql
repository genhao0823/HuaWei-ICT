-- 管理员清理已停止或心跳过期中控实例遗留的连接归属与派发租约的只追加审计。
CREATE TABLE cluster_instance_evictions (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    event_id CHAR(36) NOT NULL COMMENT '清理事件 UUID',
    instance_id CHAR(36) NOT NULL COMMENT '被清理的失效中控实例',
    actor_id BIGINT NOT NULL COMMENT '发起清理的平台管理员',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等请求标识',
    removed_owners INT UNSIGNED NOT NULL COMMENT '删除的连接归属行数',
    removed_leases INT UNSIGNED NOT NULL COMMENT '删除的派发租约行数',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 清理时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cluster_instance_evictions_event (event_id),
    UNIQUE KEY uk_cluster_instance_evictions_request (actor_id, request_id),
    KEY idx_cluster_instance_evictions_instance (instance_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='中控实例遗留归属/租约清理审计，不含 Token 或会话';
