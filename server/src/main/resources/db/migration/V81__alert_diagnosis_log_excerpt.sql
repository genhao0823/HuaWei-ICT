-- 诊断草案冻结一份作业日志摘录。摘录在写入前已去掉凭据、发布编号和提交。
-- 没有已记下的日志时为空。调用方不能提交这段文字。
ALTER TABLE project_alert_diagnoses
    ADD COLUMN log_excerpt VARCHAR(1200) NULL COMMENT '起草时冻结的作业日志摘录。已去掉凭据、发布编号和提交。没有日志时为空';
