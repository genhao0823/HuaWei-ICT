-- 项目应用运行观测保留策略：配置保留天数后，定时按批清理过期的 project_runtime_observations；
-- 已冻结在 project_alert_diagnoses.runtime_excerpt 中的诊断摘录不受清理影响。
CREATE TABLE project_observation_retentions (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    retention_days INT NOT NULL COMMENT '运行观测保留天数（1 到 3650）',
    updated_by BIGINT UNSIGNED NOT NULL COMMENT '最近配置该策略的项目负责人或平台管理员',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最近配置时间',
    PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目应用运行观测保留策略';

CREATE INDEX idx_project_runtime_observations_retention
    ON project_runtime_observations (project_id, observed_at, id);
