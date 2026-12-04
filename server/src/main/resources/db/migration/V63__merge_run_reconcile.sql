-- A4 后续：合并运行的中控对账。awaiting_confirmation 由中控按退避向 GitHub 查询合并 SHA；
-- 目标节点没有 ready 快照时先进入 syncing，自动登记 A2 源码同步，就绪后再派发测试作业。
-- 版本号接在 B1→A5 单价包（V62）之后；两包须按 V62、V63 顺序合入。
ALTER TABLE project_merge_runs
    ADD COLUMN confirm_attempts INT NOT NULL DEFAULT 0 COMMENT '中控向 GitHub 确认合并 SHA 或准备同步的已尝试次数';
ALTER TABLE project_merge_runs
    ADD COLUMN next_attempt_at DATETIME(6) NULL COMMENT 'UTC 下次对账时间；NULL 表示尽快';
ALTER TABLE project_merge_runs
    ADD COLUMN sync_id CHAR(36) NULL COMMENT '自动登记的 A2 源码同步';
CREATE INDEX idx_project_merge_runs_reconcile ON project_merge_runs (status, next_attempt_at);
ALTER TABLE project_merge_runs
    MODIFY COLUMN status VARCHAR(32) NOT NULL
    COMMENT 'awaiting_confirmation/syncing/queued/dispatched/succeeded/failed/paused/cancelled';
