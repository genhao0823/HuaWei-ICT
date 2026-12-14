-- 一次发布冻结投递方式。http 切换站点活动链接，consumer 切换后台消费者链接。
-- 缺省是 http，已有发布不改走消费者路径。
ALTER TABLE project_releases
    ADD COLUMN delivery VARCHAR(20) NOT NULL DEFAULT 'http' COMMENT 'http 或 consumer；创建时冻结';
