-- 发布所在节点对依赖实例已上报的监听地址做 TCP 检查。地址在创建时从备份回执冻结，调用方不能填写。
CREATE TABLE project_connection_checks (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    check_id CHAR(36) NOT NULL COMMENT '派给节点的检查 UUID',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    dependency_id BIGINT UNSIGNED NOT NULL COMMENT '被检查的服务依赖',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    actor_id BIGINT NOT NULL COMMENT '发起人',
    app_server_id BIGINT UNSIGNED NOT NULL COMMENT '执行拨测的发布节点',
    listen_host VARCHAR(64) NOT NULL COMMENT '冻结的监听地址',
    listen_port INT UNSIGNED NOT NULL COMMENT '冻结的监听端口',
    status VARCHAR(20) NOT NULL COMMENT 'queued/accepted/succeeded/failed/uncertain',
    reachable TINYINT NULL COMMENT '节点拨测结果。未回报前为空',
    detail VARCHAR(64) NULL COMMENT '拨测失败或超时的有界说明',
    deadline DATETIME(6) NOT NULL COMMENT 'UTC 完成截止时间',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    finished_at DATETIME(6) NULL COMMENT 'UTC 终态时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_connection_checks_id (check_id),
    UNIQUE KEY uk_project_connection_checks_request (project_id, actor_id, request_id),
    KEY idx_project_connection_checks_node (app_server_id, status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='发布节点对依赖实例监听地址的 TCP 检查';
