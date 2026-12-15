-- 恢复账本按状态与创建时间读取尚未收敛的应用账号认证检查。
CREATE INDEX idx_project_connection_auth_checks_recovery
    ON project_connection_auth_checks (status, created_at, check_id);
