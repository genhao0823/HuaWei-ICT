# 开发计划: Agent Token 生命周期审计

**日期**: 2026-12-15
**状态**: 已完成注册/轮换/撤销审计、管理员查询、H2 与隔离 MySQL 验证；真实节点凭据轮换演练仍待做

## 目标

节点 Agent Token 的注册、轮换与撤销此前只改 `servers` 上的哈希、宽限和撤销时间，没有可追溯的操作记录。新增只追加审计记录与管理员查询接口，记录谁在何时对哪个节点执行了哪种动作；不保存明文 Token、摘要、宽限截止或请求内容。撤销后关闭运行中 Agent/终端会话的既有事务提交回调保留并回归验证。

## 任务清单

- [x] `V106__agent_token_audit_events.sql`：记录 `event_id`、节点、动作（`register`/`rotate`/`revoke`）、操作者与 UTC 时间；只追加，不保存 Token、摘要或宽限信息
- [x] `AgentTokenService.register/rotate/revoke` 成功后同事务写入审计；管理接口取当前已审核平台管理员 ID，无认证的节点邀请兑换记操作者 `0`；冲突或失败动作不写审计
- [x] 新增 `GET /api/servers/{id}/agent/audit`（管理员）：按时间倒序返回最近 50 条，仅含事件 UUID、节点、动作、操作者和 UTC 时间；不存在节点返回 404；`openapi-server.json` 增加路径与 schema
- [x] 撤销仍在提交后经既有的 `AgentConnectionRegistry.revokeOnCommit` 关闭该节点运行中连接；测试验证撤销调用该回调，既有 `TerminalRelayLifecycleServiceTests` 覆盖连接/终端会话关闭与失败兜底
- [x] H2 `AgentTokenAuditTests` 覆盖注册/轮换/撤销审计、操作者、邀请系统 `0`、失败不落审计、列表与 404；`AgentTokenControllerTests` 覆盖管理员读取与普通用户拒绝
- [x] 隔离 MySQL 8.4 验证 V1–V106 迁移、V106 表列/索引与真实生命周期写入
- [ ] 在真实节点上替换 Token、等待宽限过期验证旧 Token 被拒，并观察运行中 Agent/终端被撤销断开

## 验证结果

H2 定向测试 16 项（`AgentTokenAuditTests`、既有 `AgentTokenServiceTests`、`AgentTokenControllerTests`）通过；全量 H2 与隔离 MySQL `AgentTokenAuditMySqlValidationIT` 结果见[开发日志](../logs/20261215-Agent-Token生命周期审计.md)。

## 预期时间

按审计可追溯且不含秘密、节点邀请兑换操作者可区分、撤销后连接关闭路径不回退来验收，不按日历排期。

## 依赖关系

- 既有 Agent Token 注册/轮换/撤销（`servers` Token 生命周期列）
- 既有 `AgentConnectionRegistry.revokeOnCommit` 与终端会话收口
- 管理员 `/api/servers/*/agent/**` 安全边界

## 备注

审计按每次成功动作追加，不提供请求号幂等；注册/轮换本身每次都会发新 Token，重试是新的动作。真实节点演练与企业凭据流程仍属 M4 后续环境验收。决策见[Agent Token 生命周期审计笔记](../../.agents/notes/implemented/feature/2026-12-15-agent-token-audit.md)。
