-- 节点滚动升级批次：按顺序逐台排空、确认无在途工作后由管理员完成升级并切到下一台。
CREATE TABLE server_upgrade_rollouts (
    id CHAR(36) NOT NULL COMMENT '批次 UUID',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    requested_by BIGINT UNSIGNED NOT NULL COMMENT '发起批次的平台管理员',
    target_version VARCHAR(64) NULL COMMENT '计划升级到的 Agent 版本标签，仅作记录',
    status VARCHAR(16) NOT NULL COMMENT 'active、completed 或 cancelled',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    finished_at DATETIME(6) NULL COMMENT 'UTC 完成或取消时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_server_upgrade_rollout_request (requested_by, request_id),
    KEY idx_server_upgrade_rollout_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='节点滚动升级批次';

CREATE TABLE server_upgrade_rollout_nodes (
    rollout_id CHAR(36) NOT NULL COMMENT '批次',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '节点',
    position INT UNSIGNED NOT NULL COMMENT '批次内从 1 开始的顺序',
    status VARCHAR(16) NOT NULL COMMENT 'pending、draining、upgraded 或 cancelled',
    started_at DATETIME(6) NULL COMMENT '开始排空或升级的 UTC 时间',
    finished_at DATETIME(6) NULL COMMENT '升级完成或取消的 UTC 时间',
    PRIMARY KEY (rollout_id, server_id),
    UNIQUE KEY uk_server_upgrade_rollout_position (rollout_id, position)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='滚动升级批次中的节点顺序与状态';
