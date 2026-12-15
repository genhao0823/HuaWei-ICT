-- 企业凭据主密钥多版本轮换的存量重加密审计。只记录发起人、请求号、目标密钥 ID、
-- 各表重写/已为当前密钥的计数与 UTC 时间，不保存密钥、明文凭据或密文原文。
CREATE TABLE credential_key_reencryptions (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    reencryption_id CHAR(36) NOT NULL COMMENT '重加密批次 UUID',
    actor_id BIGINT NOT NULL COMMENT '发起重加密的平台管理员',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等请求标识',
    target_key_id VARCHAR(16) NOT NULL COMMENT '目标活动密钥 ID',
    servers_reencrypted INT NOT NULL DEFAULT 0 COMMENT '本次重写的服务器行数',
    ai_configs_reencrypted INT NOT NULL DEFAULT 0 COMMENT '本次重写的用户 AI 配置行数',
    model_gateways_reencrypted INT NOT NULL DEFAULT 0 COMMENT '本次重写的项目模型网关行数',
    bootstrap_reencrypted INT NOT NULL DEFAULT 0 COMMENT '本次重写的首管理员初始化令牌行数',
    already_current INT NOT NULL DEFAULT 0 COMMENT '本次检查中已使用目标活动密钥的非空密文字段/行数',
    executed_at DATETIME(6) NOT NULL COMMENT 'UTC 重加密完成时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cred_reenc_id (reencryption_id),
    UNIQUE KEY uk_cred_reenc_actor_req (actor_id, request_id),
    KEY idx_cred_reenc_executed (executed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='企业凭据主密钥多版本重加密审计，不含密钥或凭据内容';
