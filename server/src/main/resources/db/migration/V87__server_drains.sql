-- 节点排空。进行中的发布和作业可以结束，新的不再开始。不改 servers 表，避免打乱按列序插入的测试和实体映射。
CREATE TABLE server_drains (
    server_id BIGINT UNSIGNED NOT NULL COMMENT '被排空的节点',
    requested_by BIGINT UNSIGNED NOT NULL COMMENT '发起排空的平台管理员',
    requested_at DATETIME(6) NOT NULL COMMENT 'UTC 开始排空的时间',
    PRIMARY KEY (server_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='节点排空；进行中的工作可以结束，新的不再开始';
