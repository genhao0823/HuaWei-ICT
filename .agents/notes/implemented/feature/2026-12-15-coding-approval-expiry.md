# Agent 笔记：编码任务审批过期

状态：已实现

## 先说结论

编码任务收到需要人工确认的变更（`approval` 事件）时，中控记下请求时间和 30 分钟后的截止时间。截止时间前负责人/管理员可批准或拒绝；超时后不能批准这个变更，节点下一次轮询会收到 `allow=false`，按拒绝继续任务。过期的自动拒绝不算人工审批，`project_coding_decisions` 不写行。

## 问题

原先 `awaiting_approval` 状态的变更可以一直等待人工点击，节点也只能无限等待；审批失去时效后，旧的变更内容可能已经被新代码或环境变化影响，批准执行风险增加。ZCode 式交互要求审批过期，但后端没有代价边界。

## 决策

- V94 给 `project_coding_tasks` 增加 `approval_requested_at`、`approval_expires_at`（UTC DATETIME(6) NULL）和 `(status, approval_expires_at)` 索引。历史行保持空值，不推测当时期限；无过期时间的旧待决审批保持原有行为。
- `approval` 事件到达时设置请求时间为当前 Clock UTC 时间，截止时间为 +30 分钟固定常量 `APPROVAL_TTL`；`change`、`declined`、`finished` 清空审批 ID、决定和时间字段。
- `decide` 先检查任务是否可操作/ID 匹配，然后如果过期就把任务拒决状态写成 `approval_decision=FALSE, decided_by=NULL` 再判断。批准请求遇到已过期（或自动拒绝）的状态返回 409；拒绝请求按已有拒绝收敛。
- 失败事务会回滚自动拒绝写入（例如过期后尝试批准抛 409），但 `poll` 和定时 `expireLeases` 会在下一次按同一 SQL 收敛，不会放行过期批准。
- 节点 `poll` 在待决且未决定时调用同一过期检查；命中后重新读取任务并返回 `action=decision, allow=false`，节点发 `declined` 事件后任务回到 `running` 并清空审批字段。
- 定时 `expireLeases` 先扫过期审批置拒绝，再按原 90 秒失联逻辑处理任务；过期任务若仍失联仍会进入 `uncertain`。
- 使用 `LocalDateTime.ofInstant(now, OffsetUTC)` 参与 DATETIME 比较，避免 `Timestamp.from(instant)` 受数据库/驱动时区转换造成提前或延后过期。
- Task JSON 新增 `approvalRequestedAt`/`approvalExpiresAt`（可空），OpenAPI 同步；`decision` 的 409 说明补充过期语义。

## 考虑过的备选方案

- 过期直接把任务取消或失败：节点可能已准备好变更，按拒绝让模型继续是更平滑的协议路径；真正失联仍由既有 uncertain 逻辑接管。
- 把过期时间做成项目配置/环境变量：增加一套需要文档和测试同步的配置面，首版固定 30 分钟已经明确。
- 写入 `project_coding_decisions` 记 `actor_id` 为空：表字段非空且语义是人工审批记录；自动过期只改任务决定并保留 `decided_by` 为空。

## 后果

- 待决审批最长等待 30 分钟；超过后用户再点批准会得到 409，需等节点继续后重新发起变更。
- 历史/手工写入无过期时间的 awaiting 行不会自动过期。
- 过期自动拒绝没有人工操作人；审计中可通过 `approval_decision=false` 且 `decided_by IS NULL` 区分人工拒绝。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=CodingApprovalExpiryTests,CodingServiceTests,CodingBaselineTests,ModelGatewayTests,GitHubIntegrationTests
```

覆盖有效期内 29 分钟批准并清空时间、31 分钟批准返回 409 且节点轮询收到 allow=false、`declined` 回执清理审批、定时扫描先拒绝过期审批，以及原有审批/取消/基线/模型网关回归。隔离 MySQL 8.4 上已通过 V1–V94 迁移与过期扫描用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/coding/CodingService.java`
- `server/src/main/resources/db/migration/V94__coding_approval_expiry.sql`
- `docs/openapi/openapi-coding.json`
