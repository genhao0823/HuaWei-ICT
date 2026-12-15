ALTER TABLE `alert_notifications`
    ADD COLUMN `event_type` VARCHAR(20) NOT NULL DEFAULT 'triggered' COMMENT '通知类型：triggered/resolved' AFTER `channel`;
