-- 项目成员变更审计：人工设置/撤销和 OIDC 组同步写入同一条账本。
CREATE TABLE project_member_audit (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '审计序号',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '项目',
    user_id BIGINT UNSIGNED NOT NULL COMMENT '被改动的用户',
    actor_id BIGINT UNSIGNED NULL COMMENT '发起人；OIDC 同步时为登录用户本人',
    actor_type VARCHAR(16) NOT NULL COMMENT 'user 或 oidc',
    action VARCHAR(20) NOT NULL COMMENT 'grant、change_role 或 revoke',
    from_role VARCHAR(20) NULL COMMENT '变更前角色',
    to_role VARCHAR(20) NULL COMMENT '变更后角色',
    detail VARCHAR(255) NULL COMMENT 'OIDC 组名或补充说明，不含密钥',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 变更时间',
    PRIMARY KEY (id),
    KEY idx_project_member_audit_project (project_id, id),
    KEY idx_project_member_audit_user (project_id, user_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目成员授权变更审计';
