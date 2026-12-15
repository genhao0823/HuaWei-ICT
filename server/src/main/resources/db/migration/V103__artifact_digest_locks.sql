-- 制品字节按 SHA-256 共享；上传与保留清理跨进程按摘要串行化，租约到期后可被接管。
CREATE TABLE artifact_digest_locks (
    digest CHAR(64) NOT NULL COMMENT '制品 SHA-256 摘要',
    owner_id CHAR(36) NOT NULL COMMENT '当前租约持有者 UUID',
    locked_until DATETIME(6) NOT NULL COMMENT 'UTC 租约到期时间',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最近取得或续期时间',
    PRIMARY KEY (digest),
    KEY idx_artifact_digest_locks_expiry (locked_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='制品摘要跨进程上传/清理租约';
