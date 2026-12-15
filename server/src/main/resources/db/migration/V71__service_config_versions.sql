-- 配置版本只保存非密钥项和密钥引用名。发布冻结当时的版本号，之后的新版本不改写已有发布。
CREATE TABLE service_config_versions (
    id VARCHAR(36) NOT NULL COMMENT '配置版本 ID',
    request_id VARCHAR(36) NOT NULL COMMENT '发布配置的幂等键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '配置所属环境',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务',
    version BIGINT NOT NULL COMMENT '该环境该服务内递增的配置代次',
    published_by BIGINT UNSIGNED NOT NULL COMMENT '发布配置的用户',
    published_at DATETIME(6) NOT NULL COMMENT 'UTC 发布时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_service_config_version (project_id, environment, service, version),
    UNIQUE KEY uk_service_config_request (project_id, published_by, request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='环境配置版本；不含密钥值';

CREATE TABLE service_config_entries (
    version_id VARCHAR(36) NOT NULL COMMENT '配置版本 ID',
    entry_key VARCHAR(64) NOT NULL COMMENT '非密钥配置名',
    entry_value VARCHAR(256) NOT NULL COMMENT '非密钥配置值',
    PRIMARY KEY (version_id, entry_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='环境配置的非密钥项';

CREATE TABLE service_config_secret_refs (
    version_id VARCHAR(36) NOT NULL COMMENT '配置版本 ID',
    secret_name VARCHAR(64) NOT NULL COMMENT '密钥引用名，不保存密钥值',
    PRIMARY KEY (version_id, secret_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='环境配置引用的密钥名';

CREATE TABLE service_config_heads (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    environment VARCHAR(20) NOT NULL COMMENT '环境',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务',
    version BIGINT NOT NULL DEFAULT 0 COMMENT '已分配的最后一个配置代次',
    PRIMARY KEY (project_id, environment, service)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='按环境和服务串行分配配置代次';

ALTER TABLE project_releases
    ADD COLUMN config_version_id VARCHAR(36) NULL COMMENT '发布时冻结的配置版本；未声明为空，之后的新版本不改写它';
