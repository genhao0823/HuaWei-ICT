-- 暂停只挡住新的发布和回滚。已经排队的发布仍可认领，避免暂停把进行中的切换冻住。
CREATE TABLE release_holds (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '被暂停的环境',
    service VARCHAR(64) NOT NULL COMMENT '被暂停的逻辑服务',
    held_by BIGINT UNSIGNED NOT NULL COMMENT '最近一次按下暂停的用户',
    held_at DATETIME(6) NOT NULL COMMENT 'UTC 最近一次按下暂停的时间',
    PRIMARY KEY (project_id, environment, service)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='暂停新发布和回滚；没有行表示未暂停';
