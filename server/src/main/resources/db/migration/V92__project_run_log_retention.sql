-- 项目作业日志保留策略。只清理终态作业的分段日志，保留作业行、退出码和终态报告。
CREATE TABLE project_run_log_retentions (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '项目',
    retention_days INT UNSIGNED NOT NULL COMMENT '终态作业日志超过多少天后清理，范围 1 到 3650',
    updated_by BIGINT UNSIGNED NOT NULL COMMENT '最后设置的人',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最后设置时间',
    PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目作业日志保留策略';
