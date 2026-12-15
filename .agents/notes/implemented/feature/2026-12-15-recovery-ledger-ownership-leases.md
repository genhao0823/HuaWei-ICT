# Agent 笔记：恢复账本中的连接归属与派发租约

状态：已实现

## 先说结论

恢复模式账本 `GET /api/system/recovery-ledger` 新增 `connectionOwners` 与 `dispatchLeases`：列出数据库中的 `node_connection_owners`（节点、中控实例、UTC 领取时间）和 `node_dispatch_leases`（节点、持有者、UTC 到期时间、读取时是否过期）。这些只是库内记录，不代表节点当前在线，也不触发释放或派发。

## 问题

从干净机器恢复到备份数据库时，`node_connection_owners` 与 `node_dispatch_leases` 也会随备份恢复。管理员在恢复模式开放派发前已有未收敛作业、检查、排空和健康版本视图，却看不到旧实例残留的连接归属或未过期租约，难以判断是否需要等待租约到期或确认节点重连覆盖归属。

## 决策

- 在 `RecoveryLedgerService.Ledger` 增加 `connectionOwners` 和 `dispatchLeases` 两个只读桶；按 `server_id` 排序，最多 32 行，返回 total 与 truncated。
- 连接归属只投影 server_id、instance_id 与 UTC claimed_at，不返回 session_id（会话标识非恢复对账必需）；租约投影 server_id、holder、leased_until，并以注入 Clock 的当前时刻计算 `expired`（`leased_until <= now`）。
- 查询只读；不删除行、不续租、不改变恢复模式或派发状态。管理员权限沿用账本端点 ROLE_ADMIN。
- 保持 OpenAPI required 字段、已有字段和文档语义；声明这些是数据库记录，不是实时连接状态。

## 考虑过的备选方案

- 只在恢复手册中让人手工查表：恢复账本的设计目的正是集中给出对账视图，手工 SQL 容易遗漏且无契约。
- 自动清理过期租约或连接归属：恢复阶段应避免隐式写入；真实连接重连会覆盖 ownership，租约到期自然可被其他实例接管，保留观察更安全。
- 返回 session_id：对恢复对账价值低，且扩大响应暴露的连接标识；保留实例与时间即可判断是否为旧实例。
- 复用 nodeDrains 字段：排空、连接归属与租约是不同生命周期状态，分字段表达更清楚。

## 后果

- 恢复账本新增两个响应字段；旧客户端忽略即可。
- 显示的连接归属/租约来自备份时刻的数据库，不能证明节点此刻在线或持有实例仍存活；真实跨机恢复与接管仍待演练。
- 本改动不需要新迁移（V47/V75 表已存在）。

## 验证

H2 `RecoveryLedgerTests` 覆盖归属/租约字段、排序、过期标记及既有账本字段；隔离 MySQL `RecoveryLedgerMySqlValidationIT` 覆盖 V1–V106、真实 ownership/lease 表读取与既有结果。详情见[开发日志](../../../../docs/logs/20261215-恢复账本中的连接归属与派发租约.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/RecoveryLedgerService.java`
- `server/src/test/java/cloide/server/module/system/RecoveryLedgerTests.java`
- `server/src/test/java/cloide/server/module/system/RecoveryLedgerMySqlValidationIT.java`
- `docs/openapi/openapi-system.json`
- `deploy/recovery/README.md`
