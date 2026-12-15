-- GitHub App 凭据核验记录。只保存私钥推导出的公钥指纹与当前可用的 webhook 密钥来源标记，
-- 不保存私钥、webhook 密钥或其摘要，便于轮换后由管理员确认服务正在使用哪组材料。
CREATE TABLE github_app_credential_checks (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    check_id CHAR(36) NOT NULL COMMENT '核验 UUID',
    actor_id BIGINT NOT NULL COMMENT '发起核验的管理员',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等请求标识',
    app_configured TINYINT NOT NULL COMMENT '是否配置 App ID、安装 ID 和私钥文件路径',
    private_key_readable TINYINT NOT NULL COMMENT '私钥文件是否可读且可解析为 PKCS#8 RSA 私钥',
    private_key_fingerprint CHAR(64) NULL COMMENT '由私钥推导的 RSA 公钥 SPKI SHA-256 十六进制；不可读时为空',
    webhook_secret_ready TINYINT NOT NULL COMMENT '是否至少有一个可读的 webhook 密钥来源',
    webhook_secret_sources VARCHAR(64) NOT NULL COMMENT '当前可验签来源，逗号分隔：config/file/previous-file；不含密钥',
    checked_at DATETIME(6) NOT NULL COMMENT 'UTC 核验时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_github_app_credential_checks_id (check_id),
    UNIQUE KEY uk_github_app_credential_checks_request (actor_id, request_id),
    KEY idx_github_app_credential_checks_time (checked_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GitHub App 凭据核验记录，只含非敏感指纹与来源标记';
