-- 升级检查只记下当时的备份、恢复和镜像。它不启动升级，也不回填历史作业。
CREATE TABLE middleware_upgrade_checks (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    instance_id BIGINT UNSIGNED NOT NULL COMMENT '被检查的实例',
    actor_id BIGINT NOT NULL COMMENT '记下这次检查的人',
    backup_operation_id CHAR(36) NOT NULL COMMENT '最近一次成功备份',
    restore_operation_id CHAR(36) NOT NULL COMMENT '同一归档的成功新实例恢复',
    product_image VARCHAR(200) NOT NULL COMMENT '备份清单里的镜像',
    recorded_at DATETIME(6) NOT NULL COMMENT 'UTC 记下的时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_middleware_upgrade_checks_basis (instance_id, backup_operation_id, restore_operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='中间件升级前检查记录';
