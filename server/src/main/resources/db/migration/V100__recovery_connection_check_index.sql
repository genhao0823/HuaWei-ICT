-- 恢复账本按状态与创建时间读取尚未收敛的连接检查；节点排空直接读主键表。
CREATE INDEX idx_project_connection_checks_recovery
    ON project_connection_checks (status, created_at, check_id);
