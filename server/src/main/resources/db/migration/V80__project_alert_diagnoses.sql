-- 告警诊断草案。发布编号和动作在创建时从已记下的告警详情冻结，调用方不能填写。
-- 接受之后才建立修复任务或回滚。文本来自这些记录，不是模型输出。
CREATE TABLE project_alert_diagnoses (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    diagnosis_id CHAR(36) NOT NULL COMMENT '草案 UUID',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    alert_id BIGINT UNSIGNED NOT NULL COMMENT '所属告警',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    actor_id BIGINT NOT NULL COMMENT '起草人',
    release_id CHAR(36) NULL COMMENT '冻结的发布。没有可执行发布时为空',
    service VARCHAR(64) NULL COMMENT '冻结发布的服务名',
    commit_sha VARCHAR(64) NULL COMMENT '冻结发布的提交',
    suggested_action VARCHAR(20) NOT NULL COMMENT 'repair、rollback 或 observe',
    summary VARCHAR(500) NOT NULL COMMENT '给审查者看的短说明',
    rationale VARCHAR(1200) NOT NULL COMMENT '接受时原样交给修复或回滚',
    source VARCHAR(20) NOT NULL COMMENT 'rules。本表不接收模型正文',
    status VARCHAR(20) NOT NULL COMMENT 'drafted、accepted 或 rejected',
    action_id CHAR(36) NULL COMMENT '接受后写下的告警处置',
    decision_request_id CHAR(36) NULL COMMENT '接受或拒绝的幂等标识',
    decided_by BIGINT NULL COMMENT '接受或拒绝的人',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    decided_at DATETIME(6) NULL COMMENT 'UTC 决定时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_alert_diagnoses_id (diagnosis_id),
    UNIQUE KEY uk_project_alert_diagnoses_request (project_id, actor_id, request_id),
    KEY idx_project_alert_diagnoses_alert (project_id, alert_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='由已记下的发布生成、接受后才执行的告警诊断草案';
