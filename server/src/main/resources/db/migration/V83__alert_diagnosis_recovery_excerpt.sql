-- 诊断草案冻结这条告警已经记下的恢复核验。调用方不能提交这些结论。
-- 没有成功恢复或证据对不上时为空。只保留计数，不保留路径、键名、消息编号或订单编号。
ALTER TABLE project_alert_diagnoses
    ADD COLUMN recovery_excerpt VARCHAR(1200) NULL COMMENT '起草时冻结的恢复核验摘录。只含本告警已成功恢复的计数。没有核验时为空';
