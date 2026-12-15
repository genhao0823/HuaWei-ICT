# Agent 笔记：多实例工作区路由与跨实例撤权收敛

状态：已实现

## 先说结论

多实例中控共用同一数据库时，工作区路由归属记在 `workspace_routes`，工作区停用、休眠、成员撤权或节点解绑时删除凭据与路由并递增 `workspaces.revocation_epoch`。这样实例 A 执行撤权后，实例 B 上的旧会话与旧路由立即失效，边缘网关通过 `GET /api/workspace-gateway/route` 只拿到不含票据或会话的非敏感路由视图。

## 问题

`workspace_credentials` 把票据和会话落库后，任一实例都能校验凭据；但此前没有记录工作区当前由哪个中控实例持有路由。实例 A 停用、休眠或撤权时只删凭据，其他实例仍可能保留旧路由归属，失效实例遗留的路由也没有统一清理与对账入口。

## 决策

`WorkspaceService` 在 `exchange` 成功签发会话后、`authorize` 核验会话后调用 `bindRoute`：读取工作区当前 `revocation_epoch`，按 `workspace_id` 主键写入或更新 `workspace_routes` 的 `hostname`、`project_id`、`server_id`、`instance_id`、`revocation_epoch` 与 `heartbeat_at`。多个存活实例都完成有效鉴权时，以最后一次认领为准平滑切换归属，不另建排他锁。

撤权路径集中在 `disable`、`clearCredentials`（覆盖 `MemberAccessRevoked`、`NodeUnassigned` 和节点心跳撤权）以及 `desired(..., "sleeping")`：三条路径都必须在同一事务删除 `workspace_credentials` 与 `workspace_routes`，并执行 `revocation_epoch = revocation_epoch + 1`。`clearCredentials` 的递增不能只在 `managed=TRUE` 的休眠更新里做，否则未托管工作区或已休眠工作区在成员/节点撤权时不会留下代次变化。

`resolveRoute(host)` 按域名查询工作区并左连接路由与实例：工作区不存在或已停用抛 404，成员或节点权限已撤销抛 403；路由存在但 `workspace_routes.revocation_epoch < workspaces.revocation_epoch` 时把 `instanceId` 置空且 `ownerLive=false`；实例已停止或心跳超出 45 秒时保留实例 ID 但返回 `ownerLive=false`。无路由时返回空实例与 `ownerLive=false`，不把“尚未认领”误报成工作区不存在。

`listRoutes()` 与恢复账本只返回工作区、项目、节点、实例、撤权代次和时间等非敏感字段，不返回 hostname（恢复账本）、票据、会话、Token 或摘要。`ClusterInstanceRegistry.evict` 在清理连接归属与派发租约的同一事务删除该实例的 `workspace_routes`，并把删除行数写入 `removed_workspace_routes` 与统一审计摘要 `removedWorkspaceRoutes=<n>`。

### 正确做法

- 在 `WorkspaceService` 的撤权事务内同时删除 `workspace_credentials`、删除 `workspace_routes` 并递增 `workspaces.revocation_epoch`。
- 在测试夹具中手动加载 `V108__cluster_instance_evictions.sql` 与 `V41__browser_workspaces.sql` 后再加载 `V114__workspace_cluster_routing.sql`，因为 V114 同时修改两张既有表。
- 新增响应或审计字段时只放非敏感标识、计数和时间，并给测试传入真实票据/会话断言响应不包含它们及其 SHA-256 摘要。

### 不要这样做

- 不要只在 `workspace_credentials` 删除后依赖各实例内存判断路由是否仍有效；实例 B 不共享内存，必须读数据库中的 `revocation_epoch` 与 `workspace_routes`。
- 不要把票据、会话明文或摘要放进 `workspace_routes` 或 `Route` 视图；路由表只用于定位归属与存活判定。
- 不要只在 `managed=TRUE` 的休眠更新中递增 `revocation_epoch`；成员撤权可能针对未托管或已休眠工作区，代次仍必须单调递增。
- 不要在 `evict` 中只删连接归属和派发租约而留下失效实例的路由；否则边缘网关会继续把请求导向已消失实例。

## 考虑过的备选方案

### 在实例内存中广播撤权事件

内存广播能让同一进程立即更新路由，但中控实例之间没有可靠的内存总线，实例 B 可能漏消息或晚收到；数据库中的 `revocation_epoch` 与凭据删除是共享事实源，边缘网关每次查询都能得到同一结论。

### 只在 `workspace_routes` 上按更新时间判断过期

单纯按心跳时间把旧路由当作失效无法区分“实例正常续期但工作区已被管理员停用”和“实例宕机”；单独的单调撤权代次明确表达工作区自身的撤权状态，并与实例存活判定分开处理。

### 在路由表中保存会话或票据摘要用于快速校验

路由表只需告诉网关由哪个实例持有工作区，鉴权仍由 `workspace_credentials` 承担；把票据或会话摘要复制进路由表会扩大敏感数据落点并增加同步负担。

### 失效实例清理只靠下次鉴权自然覆盖

不清理失效实例的路由时，管理员对账看到的归属与实例计数不一致，且恢复账本难以解释已停止实例仍持有路由；在 `evict` 事务内同步删除并记录计数更直接。

## 后果

- 收益：跨实例撤权、停用和休眠在同一数据库事务中收敛；管理员可从实例列表、路由列表、清理审计和恢复账本核对归属与清理结果；路由视图与账本不携带会话敏感数据。
- 代价：`exchange` 与 `authorize` 每次有效鉴权都要写一次路由行并刷新心跳，增加少量写入；`workspace_routes` 需要随 `cluster_instances` 心跳窗口（45 秒）解释 `ownerLive`。
- 需要重新评估的触发条件：若后续引入跨数据库或独立路由缓存，需要重新定义同步与失效语义；若路由写成为高并发热点，再评估批量续期或内存合并写。

## 验证

- `./mvnw test -Dtest=WorkspaceClusterRoutingTests,ClusterInstanceRegistryTests,RecoveryLedgerTests,AdminAuditTests`
- `node scripts/check-openapi.mjs`
- `node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`
- `node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`

## 适用范围

- `server/src/main/resources/db/migration/V114__workspace_cluster_routing.sql`
- `server/src/main/java/cloide/server/module/workspace/service/WorkspaceService.java`
- `server/src/main/java/cloide/server/module/workspace/controller/WorkspaceGatewayController.java`
- `server/src/main/java/cloide/server/module/system/ClusterInstanceRegistry.java`
- `server/src/main/java/cloide/server/module/system/ClusterInstanceController.java`
- `server/src/main/java/cloide/server/module/system/AdminAuditService.java`
- `server/src/main/java/cloide/server/module/system/RecoveryLedgerService.java`
- `server/src/test/java/cloide/server/module/workspace/WorkspaceClusterRoutingTests.java`
- `server/src/test/java/cloide/server/module/workspace/WorkspaceClusterRoutingMySqlValidationIT.java`
