# Agent 笔记：企业身份与平台账号的绑定

状态：已实现

## 先说结论

企业登录使用管理员预登记的发行方和大小写敏感的 subject 查找本地账号。密码登录和企业登录共用账号审核、角色检查及平台 JWT 签发；默认启用的本地密码登录保留管理员在身份服务故障时恢复访问的路径。

管理员还可以把 OIDC ID Token 中的目录组映射到项目的 viewer 或 developer 角色。用户下一次通过企业身份登录时，中控按命中的组声明同步其项目成员关系。组映射不授予 owner，项目所有者不会被组降级或移除；管理员人工改过的非 owner 角色在删除组映射时也不会被误删。

## 问题

企业的邮箱、显示名和目录组均可能变化。本地账号已经拥有项目、节点及环境的明确授权，需要保持这些授权与账号的对应关系。如果每个成员的增删和角色都靠管理员手工登记，企业目录里的人员变动无法反映到平台，也容易漏掉离职撤权。

## 决策

企业登录采用授权码流程、S256 PKCE 和五分钟浏览器绑定。数据库仅保存 state、nonce 与 verifier 摘要，换取身份之前按事务消费一次性登录状态。登录只信任管理员配置的端点，以发行方、受众、签名、nonce、有效时间和已登记映射共同判定。

组声明由配置项 `cloide.oidc.groups-claim` 指定，默认是 `groups`。只接受不超过 100 项的字符串数组，单个组名不超过 255 字节；缺失按空组处理，类型或长度不符直接拒绝登录。组名按 UTF-8 字节精确匹配。

管理员通过 `/api/admin/oidc/group-roles` 维护当前发行方下"组 → 项目 → viewer/developer"的映射，改动记录登记人与时间。每次 OIDC 登录成功后，`OidcAccounts` 按下列规则同步：

- 同一项目命中多个组时取最高角色，developer 高于 viewer。
- 非 owner 的既有成员更新到命中角色，缺少成员时自动插入；由 OIDC 写入的成员关系记在 `oidc_granted_memberships`。
- 组声明不再命中某项目且当前角色仍是上次组写入的角色时，删除成员关系并发布 `MemberAccessRevoked`；当前角色已被人工改成其他值或 owner 时保留成员，只清掉组记录。
- 项目所有者不会被组映射降级、提升或移除。
- 角色从 developer 降为 viewer 时发布 `MemberAccessRevoked`，让已建立的工作区访问按现有撤权逻辑关闭。

## 考虑过的备选方案

- 按邮件匹配已有用户会把企业身份绑定到可变字段。
- 只保留手工维护项目成员：企业目录里的人员和角色变化无法反映到平台，需要逐个手工同步。
- 从目录组自动映射到平台管理员或 owner：企业目录一旦被误配会把平台管理权和项目所有权交给错误的人，因此组映射只授予 viewer 和 developer。
- 允许组映射覆盖 owner 或把手工成员当成不可变：会让企业目录失去撤销能力，或让已是手工 developer 的用户在离开目录组后仍有权限。当前按"目录组在命中项目内是成员来源，owner 例外"处理，并在删除映射时尊重人工改成其他角色的成员。
- 用邮件或显示名匹配组：目录字段可变且大小写不稳定；这里只接受管理员配置的 claim 里的精确字符串。

## 后果

企业用户能够通过统一身份服务访问既有项目；管理员维护账号 subject 映射，企业更换发行方时需要重新登记账号。删除身份映射阻止新的企业登录，已签发会话遵循现有撤销策略。删除组映射或把用户移出目录组后，用户下一次 OIDC 登录会撤销属于该组的成员关系；在映射仍存在期间，非 owner 的手工成员改动会在下次 OIDC 登录被组声明覆盖，所以稳定撤权应调整组映射或企业目录组。`groups-claim` 配置错误或 IdP 不发组声明时会按空组撤销先前由组授予的关系，部署前需要先用 `GET /api/auth/oidc/status` 和一次真实登录核对。

## 验证

运行 `node scripts/check-openapi.mjs` 核对接口，并执行 `OidcGroupRoleTests`、`OidcStateTests` 与隔离 MySQL 上的 `OidcGroupRoleMySqlValidationIT`（已在 MySQL 8.4 跑通 V1–V90 迁移和 2 项组角色用例）。真实企业 IdP 的组声明名称、大小写与移出组后的同步需按[OIDC 管理手册](../../../../docs/ops-manual/企业OIDC登录.md)复验。

## 适用范围

适用于 `server/src/main/java/cloide/server/module/auth/oidc/`、`server/src/main/resources/db/migration/V90__oidc_group_roles.sql`、[企业 OIDC 管理手册](../../../../docs/ops-manual/企业OIDC登录.md)及[企业登录契约](../../../../docs/openapi/openapi-oidc.json)。
