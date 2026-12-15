-- 编码任务的待决变更审批有效期。历史行保持空值，不推测当时期限。
ALTER TABLE project_coding_tasks
    ADD COLUMN approval_requested_at DATETIME(6) NULL COMMENT 'UTC 审批请求到达时间';
ALTER TABLE project_coding_tasks
    ADD COLUMN approval_expires_at DATETIME(6) NULL COMMENT 'UTC 审批截止时间；超时后不允许再批准';
ALTER TABLE project_coding_tasks
    ADD KEY idx_coding_approval_expiry (status, approval_expires_at);
