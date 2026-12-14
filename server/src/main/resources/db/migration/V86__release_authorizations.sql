-- 生产新发布前的授权。绑定制品、节点、配置版本、迁移声明和链接。过期后不能再开新代次。
CREATE TABLE release_authorizations (
    id VARCHAR(36) NOT NULL COMMENT '授权编号',
    request_id VARCHAR(36) NOT NULL COMMENT '幂等请求',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '目前只接受 prod',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '目标节点',
    artifact_id VARCHAR(36) NOT NULL COMMENT '被授权的制品',
    config_version_id VARCHAR(36) NULL COMMENT '被授权的配置版本；未声明为空',
    migration_phase VARCHAR(16) NOT NULL COMMENT '被授权的迁移声明',
    delivery VARCHAR(16) NOT NULL COMMENT '被授权的链接',
    expires_at DATETIME(6) NOT NULL COMMENT 'UTC 过期时间，最长为签发后 24 小时',
    approved_by BIGINT UNSIGNED NOT NULL COMMENT '签发人',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 签发时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_release_authorizations_request (project_id, approved_by, request_id),
    KEY idx_release_authorizations_lookup (project_id, environment, service, artifact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='生产发布授权；回滚不消费这份记录';
