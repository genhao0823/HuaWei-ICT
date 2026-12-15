-- 中控实例登记与心跳。实例标识与 node_connection_owners.instance_id、
-- node_dispatch_leases.holder 使用同一个每 JVM UUID，供多实例故障核对。
CREATE TABLE cluster_instances (
    instance_id CHAR(36) NOT NULL COMMENT '每 JVM 一个的中控实例 UUID',
    started_at DATETIME(6) NOT NULL COMMENT 'UTC 实例启动登记时间',
    heartbeat_at DATETIME(6) NOT NULL COMMENT 'UTC 最近一次心跳时间',
    stopped_at DATETIME(6) NULL COMMENT 'UTC 正常停止时间；异常退出保留为空并通过心跳判断',
    PRIMARY KEY (instance_id),
    KEY idx_cluster_instances_heartbeat (heartbeat_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='多实例中控登记与心跳，不保存节点凭据';
