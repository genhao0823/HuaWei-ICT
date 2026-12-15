-- 项目部署清单确认版本。导入项目确认后的 cloide.yaml 内容按项目保存，可重复读取和版本化。
CREATE TABLE project_deployment_manifests (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    version INT UNSIGNED NOT NULL COMMENT '项目内从 1 递增的确认版本',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    confirmed_by BIGINT UNSIGNED NOT NULL COMMENT '确认人',
    manifest_sha256 CHAR(64) NOT NULL COMMENT '规范化清单 JSON 的 SHA-256',
    manifest_json MEDIUMTEXT NOT NULL COMMENT '已确认的 cloide.dev/v1alpha1 清单 JSON',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 确认时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_deployment_manifests_version (project_id, version),
    UNIQUE KEY uk_project_deployment_manifests_request (project_id, confirmed_by, request_id),
    KEY idx_project_deployment_manifests_latest (project_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目部署清单确认版本';
