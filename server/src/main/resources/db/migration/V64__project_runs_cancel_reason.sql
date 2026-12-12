-- 后端审计第一轮 #18：排队作业的超时兜底。服务端自动请求取消时记录原因，
-- 用户取消或正常结束的行为 NULL。历史行保持为空，不回填。
ALTER TABLE project_runs
    ADD COLUMN cancel_reason VARCHAR(32) NULL COMMENT '服务端自动请求取消的原因：deadline_exceeded 或 authorization_revoked；用户取消为 NULL';
