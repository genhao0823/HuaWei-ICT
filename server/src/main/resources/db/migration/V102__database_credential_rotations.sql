-- 平台数据库连接凭据热重载审计。只记录谁在何时从文件重载了哪一版连接池凭据，
-- 不保存数据库密码、密码摘要或密码文件路径。
CREATE TABLE database_credential_rotations (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    rotation_id CHAR(36) NOT NULL COMMENT '重载 UUID',
    actor_id BIGINT NOT NULL COMMENT '发起重载的平台管理员',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等请求标识',
    changed TINYINT NOT NULL COMMENT '连接池密码是否发生变化',
    rotated_at DATETIME(6) NOT NULL COMMENT 'UTC 重载并核验时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_database_credential_rotations_id (rotation_id),
    UNIQUE KEY uk_database_credential_rotations_request (actor_id, request_id),
    KEY idx_database_credential_rotations_time (rotated_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='平台数据库凭据热重载记录，不含密码或摘要';
