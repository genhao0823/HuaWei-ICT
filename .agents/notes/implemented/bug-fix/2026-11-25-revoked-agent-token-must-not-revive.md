# Agent 笔记：撤销 Agent Token 时销毁摘要，被撤销的令牌不能经轮换复活

状态：已实现

## 先说结论

撤销 Agent Token 时，数据库里的当前摘要一并清空，只保留撤销时间作为凭证。被撤销的节点要重新接入只能走 `register`，`rotate` 对它返回冲突。今后判断“节点是否已有 Token”只认一个条件：摘要非空且未撤销。违反这条的代码路径，会让一个已经因为泄露而撤销的令牌重新有效。

## 问题

撤销 Token 通常是因为令牌泄露。修复前，撤销只写撤销时间，当前摘要（Token 的 SHA-256，数据库只存它不存明文）原样保留。于是节点重新发牌只能走 `rotate`。`rotate` 的本意是把旧摘要挪进“宽限列”，让在线 Agent 在宽限窗口（默认 300 秒）内用旧 Token 完成重连。挪动的同时它把撤销时间清空，结果泄露的 Token 在宽限窗口内重新可以认证。审计在真实环境实测了这条路径，见[后端审计缺陷记录](../../../../docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md) #04。

## 决策

1. 撤销即销毁摘要。`revokeAgentToken` 同时清空当前摘要和两个宽限列，保留 `agent_token_revoked_at`。
2. `rotateAgentToken` 带 `agent_token_revoked_at IS NULL` 条件。服务层用“摘要非空且未撤销”判断是否已有 Token：已撤销的节点 `register` 放行，`rotate` 返回 409。
3. `registerAgentToken` 接受“摘要为空”或“已撤销”的行。后一个条件是给升级前撤销的行准备的。它们仍是摘要非空加撤销时间非空，不放宽的话升级后两个发牌入口都会返回 409，节点再也拿不到 Token。

新增的令牌状态写入都放在这三条语句里，不要在别处直接更新 `agent_token_hash`。任何把当前摘要复制到宽限列的操作，都必须先确认这一行没有撤销时间。

### 不要这样做

- 在已撤销的节点上调 `rotate` 重新发牌。服务层会返回 409；绕过服务层直接执行 SQL，等于让被撤销的令牌复活。
- 用 `agent_token_hash IS NOT NULL` 单独判断“节点有有效 Token”。升级前撤销的行摘要非空，但没有有效 Token。

## 考虑过的备选方案

- 只给 `rotate` 加撤销条件，摘要照旧保留。改动能少一条语句，但数据里会长期留着“摘要非空、已撤销”的行。所有读取方都要记得同时看撤销时间，漏一处就是这个缺陷的翻版。
- 加一个迁移脚本，批量清空升级前已撤销行的摘要。不用放宽 `register` 的条件，但要在升级时改存量数据，回滚到旧版本后这些节点的表现也要另外验证。最后选择放宽条件，升级时不碰存量数据。

## 后果

- 收益：撤销是一个不可逆动作。之后无论管理员怎么发牌，被撤销的 Token 都不会再被接受。
- 代价：`register` 的语义从“首次发牌”变成“首次发牌，或撤销后重新发牌”，契约和手册已同步。
- 升级前已撤销的行会一直保留旧摘要，直到该节点重新注册。这些摘要自撤销起就无法通过认证。

## 验证

- `./mvnw test -Dtest='AgentTokenServiceTests,AgentAuthenticationServiceTests'`：已撤销的节点 `register` 放行、`rotate` 冲突且不落库；撤销后宽限期的旧 Token 被拒。
- `ServerMapperMySqlValidationIT`（隔离 MySQL，`-Pmysql-validation`）：用真实认证服务走完注册、认证、撤销、`rotate` 影响 0 行、重新注册的链路，重新发牌后旧 Token 仍被拒；并覆盖升级前已撤销形态的行。

## 适用范围

- `server/src/main/resources/mapper/server/ServerMapper.xml`
- `server/src/main/java/cloide/server/module/server/service/AgentTokenServiceImpl.java`
- `server/src/main/java/cloide/server/websocket/AgentAuthenticationServiceImpl.java`
