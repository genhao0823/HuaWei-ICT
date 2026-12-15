-- 多节点滚动发布批次：按节点顺序逐台通过既有发布链路下发，任一节点失败或待核实时自动止损。
CREATE TABLE project_release_batches (
    id CHAR(36) NOT NULL COMMENT '发布批次 UUID',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等请求标识',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '目标环境：dev、test 或 prod',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务名',
    artifact_id CHAR(36) NOT NULL COMMENT '本批次统一发布的制品 UUID',
    migration_phase VARCHAR(16) NOT NULL COMMENT '迁移阶段声明：none、expand 或 contract',
    config_version_id CHAR(36) NULL COMMENT '绑定的环境配置版本 UUID；未绑定为空',
    delivery VARCHAR(16) NOT NULL COMMENT '投递链接：http 或 consumer',
    status VARCHAR(16) NOT NULL COMMENT 'active、completed、halted 或 cancelled',
    halt_reason VARCHAR(255) NULL COMMENT '自动止损原因；未止损为空',
    requested_by BIGINT UNSIGNED NOT NULL COMMENT '发起批次的操作人',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    finished_at DATETIME(6) NULL COMMENT 'UTC 完成、止损或取消时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_release_batch_request (project_id, requested_by, request_id),
    KEY idx_release_batch_scope (project_id, environment, service, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='多节点滚动发布批次';

CREATE TABLE project_release_batch_targets (
    batch_id CHAR(36) NOT NULL COMMENT '所属发布批次',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '目标节点',
    position INT UNSIGNED NOT NULL COMMENT '批次内从 1 开始的滚动顺序',
    status VARCHAR(16) NOT NULL COMMENT 'pending、deploying、healthy、failed、uncertain 或 cancelled',
    release_id CHAR(36) NULL COMMENT '已派发给该节点的发布 UUID',
    started_at DATETIME(6) NULL COMMENT '派发该节点发布的 UTC 时间',
    finished_at DATETIME(6) NULL COMMENT '该节点健康、失败、待核实或取消的 UTC 时间',
    PRIMARY KEY (batch_id, server_id),
    UNIQUE KEY uk_release_batch_position (batch_id, position),
    KEY idx_release_batch_release (release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='滚动发布批次的目标节点顺序与实际发布状态';
