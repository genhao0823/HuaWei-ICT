-- 企业 OIDC 组到项目角色的映射，以及平台记住由组映射写入的成员关系。
CREATE TABLE oidc_group_role_mappings (
    issuer VARBINARY(1024) NOT NULL COMMENT '大小写敏感的企业发行方标识',
    group_name VARBINARY(255) NOT NULL COMMENT 'ID Token 中的组标识，按 UTF-8 字节精确匹配',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '被授予成员角色的项目',
    member_role VARCHAR(20) NOT NULL COMMENT 'viewer 或 developer；不通过组授予 owner',
    assigned_by BIGINT UNSIGNED NOT NULL COMMENT '最后登记这条映射的平台管理员',
    assigned_at DATETIME(6) NOT NULL COMMENT 'UTC 最后登记时间',
    PRIMARY KEY (issuer, group_name, project_id),
    KEY idx_oidc_group_role_project (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='企业目录组到项目角色的映射';

CREATE TABLE oidc_granted_memberships (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '项目',
    user_id BIGINT UNSIGNED NOT NULL COMMENT '被授予成员的本地用户',
    member_role VARCHAR(20) NOT NULL COMMENT '由组映射写入的角色',
    group_name VARBINARY(255) NOT NULL COMMENT '最近一次命中的组标识',
    issuer VARBINARY(1024) NOT NULL COMMENT '命中的发行方',
    granted_at DATETIME(6) NOT NULL COMMENT 'UTC 最后变更时间',
    PRIMARY KEY (project_id, user_id),
    KEY idx_oidc_granted_memberships_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='由 OIDC 组映射写入的项目成员关系';
