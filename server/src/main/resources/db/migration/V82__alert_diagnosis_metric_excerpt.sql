-- 诊断草案冻结告警节点在窗口内已经记下的主机指标。调用方不能提交这些数字。
-- 没有采样时为空。
ALTER TABLE project_alert_diagnoses
    ADD COLUMN metric_excerpt VARCHAR(1200) NULL COMMENT '起草时冻结的主机指标摘录。取告警节点在告警前 30 分钟内已记下的采样。没有采样时为空';
