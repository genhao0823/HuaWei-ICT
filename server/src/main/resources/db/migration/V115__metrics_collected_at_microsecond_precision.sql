ALTER TABLE `metrics`
    MODIFY COLUMN `collected_at` DATETIME(6) NOT NULL COMMENT '指标采集时间（微秒精度）';

ALTER TABLE `metrics_ingestions`
    MODIFY COLUMN `collected_at` DATETIME(6) NOT NULL COMMENT 'Agent采样时间（微秒精度）';
