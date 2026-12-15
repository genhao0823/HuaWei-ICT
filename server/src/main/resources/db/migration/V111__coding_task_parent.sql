-- 编码任务支持父子关系：子任务只能沿用父任务的仓库与提交，并沿父任务收窄权限。
ALTER TABLE project_coding_tasks
    ADD COLUMN parent_task_id CHAR(36) NULL COMMENT '父编码任务标识；为空表示顶层任务';

CREATE INDEX idx_coding_parent
    ON project_coding_tasks (project_id, parent_task_id, created_at);
