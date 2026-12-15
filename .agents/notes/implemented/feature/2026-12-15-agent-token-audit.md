# Agent 笔记：Agent Token 生命周期审计

状态：已实现

## 先说结论

Agent Token 的注册、轮换、撤销现在都会写入只追加的 `agent_token_audit_events`（V106），记录事件 UUID、节点、动作、操作者和 UTC 时间；管理员可通过 `GET /api/servers/{id}/agent/audit` 查看最近 50 条。审计不含明文 Token、摘要、宽限截止或请求内容。撤销提交后继续关闭节点运行中连接与终端会话的既有路径。

## 问题

节点凭据轮换虽有宽限与撤销语义，但管理操作没有可查询的历史：无法区分某次 Token 变化来自管理员注册、轮换、撤销，还是节点邀请兑换；也无法在事后确认操作者。M4 要求节点凭据轮换并验证撤权对运行中会话生效，缺少审计会让问题追踪只能依赖日志或 `servers` 上被覆盖的时间字段。

## 决策

- V106 新增 `agent_token_audit_events(event_id, server_id, action, actor_id, created_at)`，`action` 为 `register`/`rotate`/`revoke`；唯一 `event_id`，`(server_id, id)` 索引支持按节点倒序查询。刻意不存 Token、摘要、哈希前缀、宽限截止或请求内容。
- 审计在现有 `AgentTokenService` 成功写入 `servers` 后的同一事务内追加；冲突/失败不落审计。动作时间使用注入 `Clock` 的 UTC。
- 操作者取 Spring Security 中已认证的 `AuthenticatedUser.id()`；节点邀请兑换（`POST /api/node-enrollments/redeem` 为匿名一次票据）等无认证系统动作记 `0`，与 `unlinked_by=0` 表示系统的惯例一致。
- 保留原有 2 参数构造器给既有测试；生产使用 `@Autowired` 的 4 参数构造器注入 `JdbcTemplate` 与 `Clock`，兼容旧单元测试且 Spring 明确选择生产构造器。
- 新增管理员 `GET /api/servers/{id}/agent/audit`，只返回最近 50 条和上述五个字段；节点不存在返回 404。安全配置原本已把 `/api/servers/*/agent/**` 限制为管理员，非管理员 403。
- 撤销仍调用 `AgentConnectionRegistry.revokeOnCommit`，在事务提交后先关闭该节点终端会话再关闭 Agent socket；本次只增加审计与回调断言，不变更该行为。

## 考虑过的备选方案

- 直接把审计写到 `servers` 现有时间列：只保留最后一次，无法区分动作序列和操作者，也不能保留历史；独立只追加表更完整。
- 审计表保存 Token 摘要或宽限时间：摘要可能帮助离线猜测低熵凭证，宽限细节也非审计必需；只保存动作与时间。
- 给接口新增请求号幂等：既有注册/轮换接口每次成功都会生成新 Token，重试本身就是新动作；为保持现有 API 兼容不引入新请求体。
- 在 Service 内强制 `ProjectAccess.requireAdmin()`：节点邀请兑换走匿名路径调用 `register`，强制管理员会破坏 enrollment；管理员边界由既有安全配置与控制器层保证，操作者仍记录为 0。
- 不记录邀请兑换的来源：会丢失节点首次准入的审计线索；用操作者 0 明确标记系统/邀请动作。

## 后果

- 管理 API 只增一个只读端点；旧客户端不受影响。
- 审计按成功动作追加，没有幂等去重；运维需以事件时间与动作顺序理解多次重试。
- 真实节点上 Token 替换、宽限过期拒绝和运行中会话断开的现场演练仍未做；连接关闭路径由单元测试覆盖。
- 审计表未设置自动清理策略，长期保留可用于轮换追溯。

## 验证

H2 `AgentTokenAuditTests` 覆盖注册/轮换/撤销审计与操作者、邀请系统 `0`、失败不落审计、倒序查询与 404；`AgentTokenControllerTests` 覆盖管理员读取与普通用户拒绝；隔离 MySQL `AgentTokenAuditMySqlValidationIT` 覆盖 V1–V106、表列/索引与真实生命周期写入。详情见[开发日志](../../../../docs/logs/20261215-Agent-Token生命周期审计.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/server/service/AgentTokenService.java`
- `server/src/main/java/cloide/server/module/server/service/AgentTokenServiceImpl.java`
- `server/src/main/java/cloide/server/module/server/controller/AgentTokenController.java`
- `server/src/main/resources/db/migration/V106__agent_token_audit_events.sql`
- `server/src/test/java/cloide/server/module/server/service/AgentTokenAuditTests.java`
- `server/src/test/java/cloide/server/module/server/service/AgentTokenAuditMySqlValidationIT.java`
- `docs/openapi/openapi-server.json`
- `docs/openapi/README.md`
- `docs/tech-summary/database-design.md`
