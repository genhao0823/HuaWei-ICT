CREATE TABLE project_run_steps (
    job_id VARCHAR(36) NOT NULL COMMENT '作业 UUID',
    step_key VARCHAR(64) NOT NULL COMMENT '节点给出的步骤名',
    phase VARCHAR(16) NOT NULL COMMENT 'started 表示开始，effect 表示已经发生的外部效果',
    detail VARCHAR(512) NOT NULL COMMENT '有界说明，不含密钥值',
    recorded_at DATETIME(6) NOT NULL COMMENT 'UTC 首次记下的时间',
    PRIMARY KEY (job_id, step_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='已经到达中控的作业步骤；进度在日志，终态在 project_runs';
