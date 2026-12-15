-- 节点上报的项目应用观测。错误率、消息积压和节点日志只通过节点令牌写入；诊断草案在起草时冻结同一节点窗口内的摘录。
CREATE TABLE project_runtime_observations (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    observation_id CHAR(36) NOT NULL COMMENT '调用方幂等标识 UUID',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '上报节点',
    environment VARCHAR(20) NOT NULL COMMENT '项目环境',
    service VARCHAR(64) NOT NULL COMMENT '逻辑服务',
    kind VARCHAR(20) NOT NULL COMMENT 'error_rate、backlog 或 node_log',
    numeric_value DECIMAL(18,6) NULL COMMENT 'error_rate 百分比或 backlog 消息数',
    log_excerpt VARCHAR(1200) NULL COMMENT '已脱敏的节点日志摘录',
    observed_at DATETIME(6) NOT NULL COMMENT 'UTC 观测时间',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 接收时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_runtime_observations_id (observation_id),
    KEY idx_project_runtime_observations_window (project_id, server_id, environment, observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='节点上报的项目应用观测';

-- 诊断草案冻结同一节点在告警前 30 分钟内上报的应用错误率、消息积压和节点日志。调用方不能提交这段文字。
ALTER TABLE project_alert_diagnoses
    ADD COLUMN runtime_excerpt VARCHAR(1200) NULL COMMENT '起草时冻结的应用观测摘录：错误率、消息积压和已脱敏节点日志。没有观测时为空';
