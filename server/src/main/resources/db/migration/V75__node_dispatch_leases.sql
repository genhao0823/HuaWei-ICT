CREATE TABLE node_dispatch_leases (
    server_id BIGINT NOT NULL COMMENT '目标节点',
    holder VARCHAR(36) NOT NULL COMMENT '当前持有派发权的中控实例',
    leased_until DATETIME(6) NOT NULL COMMENT 'UTC 租约到期时间，到期后其它实例可以接管',
    PRIMARY KEY (server_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='节点派发租约。持有者才能发出或重发该节点的作业';
