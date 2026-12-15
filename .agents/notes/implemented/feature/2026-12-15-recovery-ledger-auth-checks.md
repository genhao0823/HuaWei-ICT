# Agent 笔记：恢复账本中的应用账号认证检查

状态：已实现

## 先说结论

恢复模式放开派发前的 `GET /api/system/recovery-ledger` 新增 `authChecks`，只列出尚未收敛（`queued`、`accepted`、`uncertain`）的应用账号认证检查。每条只含检查号、项目、执行中间件节点、状态和依赖编号；实例路径、类型、认证结果、失败说明和凭据都不出现。V105 增加按状态与创建时间的读取索引。

## 问题

V104 引入应用账号认证检查后，`project_connection_auth_checks` 会有排队、已接单或超时未收敛的记录。恢复模式账本已列出未收敛连接检查、中间件操作和节点排空，却没有列出认证检查；管理员按账本对账时可能遗漏这些后台工作，误以为可开放新派发。认证检查记录还可能含失败说明和实例引用，不能直接照搬完整表行。

## 决策

- 在 `RecoveryLedgerService.Ledger` 增加 `authChecks` 桶，与连接检查同样只筛选 `queued/accepted/uncertain`，排序 `created_at, check_id`，每页最多 32 行，带 total 与 truncated。
- 字段仅投影 `check_id`、`project_id`、`middleware_server_id AS server_id`、`status` 和 `CONCAT('dependency ', dependency_id) AS detail`；不读取也不返回 `instance_path`、`kind`、`authenticated`、`detail`、凭据或结果。
- V105 在 `(status, created_at, check_id)` 建立索引，支持恢复账本按开放状态读取；不改变 V104 业务检查表的约束或写入路径。
- OpenAPI 系统契约同步说明并为此字段加入 required，保持既有字段和 ROLE_ADMIN 权限不变。

## 考虑过的备选方案

- 复用 `connectionChecks` 字段混放两类检查：两类检查执行节点不同（发布节点 vs 中间件节点），且后续可能分别扩展，混放会让前端无法区分；独立 `authChecks` 更清晰。
- 返回完整行含 `detail`：失败说明可能含有环境信息，恢复账本已明确不暴露非必要细节；仅保留依赖编号和状态。
- 不建索引直接查：恢复账本按状态过滤；V104 节点索引不覆盖状态+时间，V105 与 V100 保持同样读取模式。
- 只列 queued/accepted 排除 uncertain：uncertain 代表结果未知，恢复对账更需要核对；终态 succeeded/failed/cancelled 不列。

## 后果

- 账本响应新增字段，旧客户端忽略即可；OpenAPI 已更新。
- 仍只覆盖当前数据库，不包含节点真实在线状态、Redis 会话或源库备份后的变化。
- 跨机从备份恢复后仍需人工按这份账本与外部记录核对，真实跨机演练未做。

## 验证

H2 `RecoveryLedgerTests` 覆盖状态过滤、依赖详情、终态排除与既有字段；隔离 MySQL `RecoveryLedgerMySqlValidationIT` 验证 V1–V105、V105 索引和真实 MySQL 读取。详情见[开发日志](../../../../docs/logs/20261215-恢复账本中的应用账号认证检查.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/RecoveryLedgerService.java`
- `server/src/main/resources/db/migration/V105__recovery_auth_check_index.sql`
- `server/src/test/java/cloide/server/module/system/RecoveryLedgerTests.java`
- `server/src/test/java/cloide/server/module/system/RecoveryLedgerMySqlValidationIT.java`
- `docs/openapi/openapi-system.json`
- `docs/tech-summary/database-design.md`
