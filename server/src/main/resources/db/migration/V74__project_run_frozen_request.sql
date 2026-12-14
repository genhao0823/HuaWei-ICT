ALTER TABLE project_runs
    ADD COLUMN action_version INT NOT NULL DEFAULT 1 COMMENT '创建时冻结的作业协议版本';

ALTER TABLE project_runs
    ADD COLUMN parameter_digest VARCHAR(64) NOT NULL DEFAULT '' COMMENT '创建时的参数摘要；迁移前的作业为空';

ALTER TABLE project_runs
    ADD COLUMN deadline_at DATETIME(6) NULL COMMENT '创建时冻结的截止时间；空则仍按创建时间加 30 分钟';
