-- 一个项目环境里同时有多少条未终态作业。没有这一行时用平台默认。
CREATE TABLE project_job_quotas (
    project_id BIGINT NOT NULL COMMENT '项目',
    environment VARCHAR(20) NOT NULL COMMENT 'dev、test 或 prod',
    max_open INT UNSIGNED NOT NULL COMMENT 'queued、dispatched、running、cancelling 的上限',
    updated_by BIGINT NOT NULL COMMENT '最后一次写下这个上限的人',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (project_id, environment)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目环境的未终态作业配额';
