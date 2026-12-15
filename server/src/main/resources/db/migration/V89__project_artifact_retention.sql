-- 项目制品保留策略。只清理超过期限且没有被发布、生产授权或签收证据引用的制品。
CREATE TABLE project_artifact_retentions (
    project_id BIGINT UNSIGNED NOT NULL COMMENT '项目',
    retention_days INT UNSIGNED NOT NULL COMMENT '未引用制品超过多少天后清理，范围 1 到 3650',
    updated_by BIGINT UNSIGNED NOT NULL COMMENT '最后设置的人',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最后设置时间',
    PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目制品保留策略';

-- 清理制品内容时按摘要核对是否还有别的项目或作业引用同一份字节。
CREATE INDEX idx_project_artifacts_sha256 ON project_artifacts (sha256);
