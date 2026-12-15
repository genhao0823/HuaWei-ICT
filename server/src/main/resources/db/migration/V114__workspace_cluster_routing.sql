-- 工作区多实例路由归属与跨实例撤权代次。
ALTER TABLE workspaces
    ADD COLUMN revocation_epoch BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '跨实例撤权代次；停用、休眠、成员撤权或节点解绑时单调递增';

CREATE TABLE workspace_routes (
    workspace_id CHAR(36) NOT NULL COMMENT '工作区 UUID',
    hostname VARCHAR(253) NOT NULL COMMENT '工作区独立域名',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '目标开发节点',
    instance_id CHAR(36) NOT NULL COMMENT '当前持有该工作区路由的中控实例 UUID',
    revocation_epoch BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '建立路由时绑定的工作区撤权代次',
    routed_at DATETIME(6) NOT NULL COMMENT 'UTC 首次认领路由时间',
    heartbeat_at DATETIME(6) NOT NULL COMMENT 'UTC 最近一次鉴权/路由续期时间',
    PRIMARY KEY (workspace_id),
    UNIQUE KEY uk_workspace_routes_hostname (hostname),
    KEY idx_workspace_routes_instance (instance_id, workspace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='多实例中控的工作区路由归属表，不含会话明文或票据';

ALTER TABLE cluster_instance_evictions
    ADD COLUMN removed_workspace_routes INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '删除的失效工作区路由行数';
