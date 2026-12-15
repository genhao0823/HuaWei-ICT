ALTER TABLE project_runs
    ADD COLUMN environment VARCHAR(20) NULL COMMENT '创建时冻结的项目环境；迁移前的作业为空，不参与环境串行';

CREATE INDEX idx_project_runs_environment_queue ON project_runs (project_id, environment, status, id);
