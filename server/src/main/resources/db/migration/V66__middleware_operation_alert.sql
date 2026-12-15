-- 恢复作业可以指向触发时已经冻结的项目告警。历史作业保持为空，不回填。
ALTER TABLE project_middleware_operations
    ADD COLUMN alert_id BIGINT UNSIGNED NULL COMMENT '这次恢复回应的项目告警，未关联为空';
CREATE INDEX idx_middleware_operations_alert ON project_middleware_operations (project_id, alert_id);
