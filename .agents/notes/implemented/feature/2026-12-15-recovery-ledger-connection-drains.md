# Agent 笔记：恢复账本中的连接检查与节点排空

状态：已实现

## 先说结论

恢复模式账本新增 `connectionChecks` 与 `nodeDrains` 两个只读视图：前者列出尚未收敛的连接检查（queued/accepted/uncertain），只给项目、执行节点、状态和依赖编号，不暴露监听地址；后者列出当前仍排空的节点、发起人和 UTC 请求时间。账本仍只读当前数据库，不放开派发。

## 问题

连接检查和节点排空都是会阻断或影响恢复后派发的状态，但此前 `GET /api/system/recovery-ledger` 没有列出它们。管理员在放开派发前无法从账本看到某台节点仍被排空，或仍有节点拨测处于 queued/accepted/uncertain；跨机恢复时容易遗漏这两种未收敛状态。

## 决策

- `connectionChecks` 复用 `Bucket` 结构，查询 `project_connection_checks` 中 `status IN ('queued','accepted','uncertain')` 的行；`detail` 只写 `dependency <id>`，不返回 `listen_host`、`listen_port`、`detail`、地址或节点拨测结果。按 `created_at, check_id` 排序，最多 32 行，保留总数与截断标记。
- `nodeDrains` 直接读取 `server_drains`（行存在即活动排空），按 `requested_at, server_id` 排序，最多 32 行；字段为 `serverId`、`requestedBy` 与按 UTC `Z` 写出的 `requestedAt`，不返回主机名。
- V100 新增索引 `idx_project_connection_checks_recovery (status, created_at, check_id)`，支持全局账本按状态和时间读取，避免全表扫描。
- 权限与既有账本一致：控制器仍受平台管理员接口边界保护，服务内 `ProjectAccess.requireAdmin()` 拒绝普通成员和未审核管理员。
- `server_drains` 只保存活动排空，停止排空删除行，因此账本无需按时间过滤历史排空。工作区打开、旧命令域等不在本次范围。

## 考虑过的备选方案

- 把连接检查混入现有 `releases`/`runs` 槽位：字段语义不同，容易误读；独立 bucket 更清晰。
- 在账本返回监听地址或失败 detail：恢复账本已明确不返回主机名/证据正文，监听地址属于运行细节且可能帮助定位内网拓扑；只留依赖编号。
- 返回历史排空：`server_drains` 不保留历史，历史排空属于操作审计而非恢复前未收敛状态。
- 不建索引直接扫描：连接检查表会随项目和拨测增长，V100 索引为恢复账本的按状态读取提供确定性访问路径。

## 后果

- 管理员在放开派发前可以从账本看到连接检查和排空节点；应用错误率、消息积压和节点日志仍未进入告警诊断，不属于本项。
- 账本只代表当前数据库快照，不代表源库备份后的变化；跨机恢复演练仍待做。
- 新增索引在 V79 既有表和 MySQL/H2 上验证；没有修改既有表结构或历史迁移。

## 验证

H2 `RecoveryLedgerTests` 验证连接检查过滤/详情与节点排空读取及权限；隔离 MySQL `RecoveryLedgerMySqlValidationIT` 验证 V100 索引存在、账本在真实 MySQL 上读到开放的连接检查、排空节点和最新 schema 版本。详情见[开发日志](../../../../docs/logs/20261215-恢复账本中的连接检查与节点排空.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/RecoveryLedgerService.java`
- `server/src/main/resources/db/migration/V100__recovery_connection_check_index.sql`
- `docs/openapi/openapi-system.json`
