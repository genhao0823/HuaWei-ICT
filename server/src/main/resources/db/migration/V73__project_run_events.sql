CREATE TABLE project_run_events (
    job_id VARCHAR(36) NOT NULL COMMENT '作业 UUID',
    seq INT NOT NULL COMMENT '该作业内从 1 递增的状态序号',
    kind VARCHAR(20) NOT NULL COMMENT '这次提交后的状态',
    detail VARCHAR(64) NOT NULL COMMENT '取消原因等短说明，不含输出和密钥',
    recorded_at DATETIME(6) NOT NULL COMMENT 'UTC 与状态变更一起提交的时间',
    PRIMARY KEY (job_id, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='作业状态变更；与 project_runs 的同一次写入一起提交';
