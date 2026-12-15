-- 项目编码模型网关 API Key 轮换审计。只保存新密钥的 SHA-256 摘要和末四位掩码，不保存明文。
CREATE TABLE project_model_gateway_key_rotations (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT NOT NULL COMMENT '项目',
    request_id CHAR(36) NOT NULL COMMENT '轮换请求幂等键',
    rotated_by BIGINT NOT NULL COMMENT '发起轮换的项目负责人或平台管理员',
    previous_version INT NOT NULL COMMENT '轮换前的策略版本',
    version INT NOT NULL COMMENT '轮换后递增到的新策略版本',
    api_key_sha256 CHAR(64) NOT NULL COMMENT '新密钥 SHA-256 摘要，用于识别同请求号换参数',
    api_key_masked VARCHAR(64) NOT NULL COMMENT '新密钥末四位掩码',
    rotated_at DATETIME(6) NOT NULL COMMENT 'UTC 轮换时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_gateway_rotation_request (project_id, rotated_by, request_id),
    KEY idx_model_gateway_rotation_project (project_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='编码模型网关 API Key 轮换记录';
