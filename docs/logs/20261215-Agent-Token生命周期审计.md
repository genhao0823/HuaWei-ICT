# 开发日志: Agent Token 生命周期审计

**日期**: 2026-12-15
**状态**: 已完成注册/轮换/撤销审计、管理员查询、H2 与隔离 MySQL 验证；真实节点凭据轮换演练待做

## 本次完成

- 新增 `V106__agent_token_audit_events.sql`：记录 `event_id`、节点、动作（`register`/`rotate`/`revoke`）、操作者和 UTC 时间；不保存明文 Token、Token 摘要或轮换宽限。
- `AgentTokenServiceImpl` 在注册/轮换/撤销成功后同事务追加审计；操作者从已认证的 `AuthenticatedUser` 取平台管理员 ID，节点邀请兑换等无认证系统动作记 `0`；失败或冲突不写审计。撤销继续调用 `AgentConnectionRegistry.revokeOnCommit` 关闭运行中连接。
- 新增 `GET /api/servers/{id}/agent/audit`（管理员），返回最近 50 条（倒序）事件，仅含事件 UUID、节点、动作、操作者和 UTC 时间；不存在节点返回 404。
- 更新 `openapi-server.json`（含 `AgentTokenAuditEvent` schema）、OpenAPI README 端点数（20 路径 / 27 端点）、数据库设计、M4 进度、计划与决策笔记；新增 `AgentTokenAuditTests`、`AgentTokenAuditMySqlValidationIT` 和控制器用例。

## 验证

2026-12-15 18:12–18:14（Asia/Shanghai）在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=AgentTokenAuditTests,AgentTokenServiceTests,AgentTokenControllerTests
```

16 项通过（`AgentTokenAuditTests` 2、`AgentTokenServiceTests` 7、`AgentTokenControllerTests` 7）。覆盖注册/轮换/撤销审计与操作者、邀请系统 `0`、冲突不落审计、审计不含 Token/摘要列、撤销调用 `revokeOnCommit`、管理员查询与普通用户拒绝。

18:14–18:16 在隔离 MySQL 8.4 一次性容器（经 SSH 隧道连回环，库名 `cloide_validation_tokenaudit`）运行：

```sh
sh ./mvnw -B -ntp -Pmysql-validation -Dit.test=AgentTokenAuditMySqlValidationIT test-compile failsafe:integration-test failsafe:verify
```

2 项通过；首次运行因测试断言 `queryForMap` 读取 3 行报错，修正为计数/取最新一行后通过。Flyway 成功执行 V1–V106 共 106 条迁移，V106 表列类型/唯一与普通索引、真实 MySQL 注册→轮换→撤销→审计读取和节点撤销状态通过。容器、镜像、SSH 隧道与临时文件已删除，本地和远端 13306 无监听。

18:17 首次全量运行因既有 `AcceptanceServiceTests#failedConsumerStaysBesideTheHealthySite` 偶发断言失败一次，定向重跑及 18:19 全量重跑通过；最终全量 1304 项通过，0 失败、0 错误、0 跳过。`node scripts/check-openapi.mjs` 20 份契约全部通过（服务器契约 20 路径 / 27 端点）；51 篇 active 笔记与 355 篇文档链接检查通过。

## 下一步

在真实节点上替换 Token 并等待宽限过期验证旧 Token 被拒，观察运行中 Agent/终端被撤销断开；提交 PR 自审后合入 preview。
