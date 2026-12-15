-- 同一环境下，已有发布目标的服务依赖哪一个已登记中间件。不表示连接已经测通。
CREATE TABLE project_service_dependencies (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '服务所在环境',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务',
    instance_id BIGINT UNSIGNED NOT NULL COMMENT '被依赖的中间件实例',
    actor_id BIGINT NOT NULL COMMENT '记下这条依赖的人',
    recorded_at DATETIME(6) NOT NULL COMMENT 'UTC 记下的时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_service_dependencies_edge (project_id, environment, service, instance_id),
    KEY idx_project_service_dependencies_instance (project_id, instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='环境下的服务依赖哪一个已登记中间件';
