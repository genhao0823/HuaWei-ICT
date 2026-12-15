# Agent 笔记：项目成员变更审计

状态：已实现

## 先说结论

人工修改项目成员和 OIDC 目录组同步写入同一张只追加的审计账本 `project_member_audit`。每条记录写明项目、被改成员、发起人、来源（人工或 OIDC）、动作（授予/改角色/撤销）、前后角色和时间；OIDC 同步还把命中的组名放在 `detail`。只有项目负责人和平台管理员能按项目游标读取，普通成员被拒绝。

审计写入和成员变更在同一个事务里：成员变更失败或 OIDC 登录失败时不会留下孤立审计，成功的变化也不会缺记录。

## 问题

平台已经有告警、作业、发布和中间件审计，但项目成员权限的变动没有历史：管理员改掉一个开发者的角色或把人移出项目后，只能看到当前成员表，回答不了谁在什么时候做了什么授权变更；OIDC 组同步自动加入或撤销成员时更难追溯。

## 决策

- 表 `project_member_audit` 只追加，不自增以外不提供 UPDATE/DELETE API。字段：`project_id`、`user_id`、可空的 `actor_id`、`actor_type`（`user` 或 `oidc`）、`action`（`grant`/`change_role`/`revoke`）、`from_role`、`to_role`、可空的 `detail` 和 UTC `created_at`。索引按 `(project_id, id)` 和 `(project_id, user_id, id)`。
- 人工路径：`ProjectService.create` 给首位所有者记一条 `grant`；`setMember` 只在新增成员或角色确实变化时写 `grant`/`change_role`；同角色重复设置不写空记录；`removeMember` 真正删除成员行时写 `revoke`。发起人是当前登录用户。
- OIDC 路径：`OidcAccounts` 在组同步自动加入成员、改变非 owner 角色或按组撤销成员时写一条 `actor_type='oidc'` 记录，`actor_id` 为登录用户本人，`detail` 为命中的组名（最长截断到 255 字符，不含密钥值）。角色未变、项目 owner 被保留或人工改动导致跳过规则判断时不写记录。
- 读取接口 `GET /api/projects/{projectId}/member-audit`：调用 `ProjectAccess.requireOwner`，因此只有项目负责人和平台管理员可读，viewer/developer 403，跨项目与不存在项目一视同仁返回 404。`after` 为递增 ID 游标，`limit` 1–100，`userId` 可选按成员过滤；非法参数返回 40002。
- 记录写入和成员变更共用同一 `JdbcTemplate` 连接与事务；OIDC 登录同步抛错或事务回滚时，审计行一起回滚。
- `detail` 只放目录组名或空，不放角色凭据、token 或密钥。

## 考虑过的备选方案

- 只在读取当前成员表时临时拼差异：无法知道历史变化，也无法回答是谁改的。
- 把审计写进日志文件：不能按项目/成员游标查询，运维日志轮转后丢失。
- 把审计塞进现有全局审计或告警表：项目隔离和权限边界不同，跨项目过滤会泄漏存在性；单独的项目键控表更容易保持 404/403 语义。
- OIDC 每次登录都写一条：重复登录会污染人类阅读的审计流；只有在成员关系实际变化时写。
- 让普通项目成员读审计：成员变更列表包含其他成员和 OIDC 组名，按最小权限收窄到负责人/管理员。

## 后果

- 负责人和管理员能按时间顺序追溯项目成员的授予、改角色和撤销，包括 OIDC 自动同步来源。
- 同角色重复设置不产生记录，因此审计记录数小于请求数；需要证明“调用过但无变化”要看其他日志，不在本账本语义内。
- 直连数据库手工改 `project_members` 不会自动写入本账本；平台 API 与 OIDC 登录路径会写。
- 已有 OIDC 组角色测试、项目流测试和工作区测试的 H2 夹具需加载 V91 迁移，否则成员操作因缺少审计表失败。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=MemberAuditTests,OidcGroupRoleTests,ProjectFlowTests,WorkspaceGatewayTests,ProjectPermissionMatrixTests
```

覆盖人工授予、改角色、同角色不写、撤销、按成员过滤与游标、非法游标/上限/过滤参数，OIDC 同步写入来源与组名，以及权限矩阵。隔离 MySQL 8.4 上已通过 V1–V91 迁移与组角色/审计用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/project/service/MemberAuditService.java`
- `server/src/main/java/cloide/server/module/project/controller/MemberAuditController.java`
- `server/src/main/java/cloide/server/module/project/service/ProjectService.java`
- `server/src/main/java/cloide/server/module/auth/oidc/OidcAccounts.java`
- `server/src/main/resources/db/migration/V91__project_member_audit.sql`
- `docs/openapi/openapi-project.json`
