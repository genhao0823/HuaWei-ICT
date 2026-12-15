-- 中间件应用账号认证检查：由持有实例目录凭据的中间件节点执行，不接收调用方提交的凭据或结果。
CREATE TABLE project_connection_auth_checks (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    check_id CHAR(36) NOT NULL COMMENT '派给中间件节点的检查 UUID',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    dependency_id BIGINT UNSIGNED NOT NULL COMMENT '被检查的服务依赖',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    actor_id BIGINT NOT NULL COMMENT '发起人',
    middleware_server_id BIGINT UNSIGNED NOT NULL COMMENT '执行认证检查的中间件节点',
    instance_id BIGINT UNSIGNED NOT NULL COMMENT '被检查的中间件实例',
    kind VARCHAR(32) NOT NULL COMMENT '实例类型',
    status VARCHAR(20) NOT NULL COMMENT 'queued/accepted/succeeded/failed/cancelled/uncertain',
    authenticated TINYINT NULL COMMENT '应用账号认证结果；未回报前为空',
    detail VARCHAR(64) NULL COMMENT '认证失败或超时的有界说明',
    deadline DATETIME(6) NOT NULL COMMENT 'UTC 完成截止时间',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    accepted_at DATETIME(6) NULL COMMENT 'UTC 节点接单时间',
    finished_at DATETIME(6) NULL COMMENT 'UTC 终态时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_connection_auth_checks_id (check_id),
    UNIQUE KEY uk_project_connection_auth_checks_request (project_id, actor_id, request_id),
    KEY idx_project_connection_auth_checks_node (middleware_server_id, status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='中间件节点对实例应用账号的认证检查';
