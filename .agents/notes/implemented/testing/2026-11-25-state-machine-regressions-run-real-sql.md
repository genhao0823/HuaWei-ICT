# Agent 笔记：状态机和 SQL 条件的回归必须执行真实 SQL

状态：已实现

## 先说结论

涉及状态流转或 SQL 条件的回归用例，必须让真实的 Mapper XML 在数据库上执行，不能把 Mapper 换成替身后只断言“某个方法被调用过”。2026-11-23 后端审计确认的缺陷里有多条长期没被发现，原因是现有用例把 Mapper 替换掉了：条件写错的 SQL 照样让测试全绿。这类用例放在 `*MapperMybatisTests`（H2 加真实 XML），需要验证 MySQL 方言的再放进 `*MySqlValidationIT`。

## 问题

以审计的两条为例。#05 里“下发失败置 failed”的 SQL 条件写成了 `pending_approval`，而这条语句只在状态已经是 `approved` 之后才被调用，永远影响 0 行。现有用例用 `verify(runMapper).markFailed(...)` 断言“调用过”，所以一直通过。#01 同理：`ProjectAccess` 被替换之后，“调度线程拿不到登录主体”在单测里不可见。这些用例共同的问题是，被替换掉的恰好是出问题的那一层。

## 决策

- 状态流转和 SQL 条件的回归，放在 `server/src/test/java/.../mapper/*MapperMybatisTests`：H2 开 `MODE=MySQL`，用真实的 Mapper XML 建会话。
- 表结构优先取真实迁移脚本（`ResourceDatabasePopulator`）。脚本里有 H2 不接受的方言时，按脚本里的列定义手工建表，并在用例里注明原因。
- 需要验证 MySQL 方言的行为（`ON UPDATE`、`FOR UPDATE`、批量更新的影响行数等）放进 `*MySqlValidationIT`，沿用环境变量门控。
- 服务层检查 SQL 影响行数的地方，单测要同时覆盖“影响 1 行”和“影响 0 行”两条分支。
- 写修复用例时先在修复前跑一次，确认它失败，再改代码。

### 不要这样做

- 把 Mapper 声明成 `@Mock` 之后，用 `verify(mapper).updateX(...)` 证明状态机正确。它只能证明服务调用了这个方法，证明不了 SQL 的条件对不对。
- 为了让用例通过而放宽生产代码的校验，或只在替身里返回 1。

## 考虑过的备选方案

- 把 Mapper 层全部换成 Testcontainers 加真实 MySQL。方言最真实，但仓库目前没有 Testcontainers，本地和 CI 都要新准备容器环境。留给缺陷记录 #26 的 CI 门禁一起评估。
- 只在服务层单测里增加人工检查。成本最低，但这次的缺陷恰恰都藏在被替换掉的那一层。

## 后果

- 收益：SQL 条件写错、影响行数被丢弃这类问题在单测阶段就会暴露。
- 代价：这类用例比替身用例慢，建表代码更多。H2 与 MySQL 的方言差异仍然存在，关键语句要另做 MySQL 集成验证。
- CI 门禁（2026-12-12 补，后端审计 #26）：`verify-server.yml` 增加 `Verify Server (MySQL validation)` job，在 MySQL 8.4 服务容器上跑 `./mvnw -Pmysql-validation verify`。单测排除 Flyway，迁移脚本写错或方言用错此前只有连真实 MySQL 启动才暴露，现在每个 PR 都会跑。
- 门禁的口径：服务容器只绑回环、口令是临时值、库名含 `validation`；实例带 `TZ=Asia/Shanghai`，JVM 也是 `Asia/Shanghai`，应用连接固定按 UTC，两者不同才是真实的缺陷环境。密钥用测试配置 `application-test.yml` 里的值，job 不传 `JWT_SECRET` / `AES_GCM_KEY`。

## 验证

- `./mvnw test -Dtest='SourceSyncTests,AlertRecordLifecycleMybatisTests,AlertRecordCleanupMapperMybatisTests,CommandRunMapperMybatisTests'`
- `./mvnw -Pmysql-validation verify`（需要隔离的 MySQL 和环境变量门控，见 `hwict-tests` 的 `references/java-spring.md`；命令与 CI 的 `Verify Server (MySQL validation)` job 相同）

## 适用范围

- `server/src/test/java/cloide/server/module/alert/mapper/AlertRecordLifecycleMybatisTests.java`
- `server/src/test/java/cloide/server/module/command/mapper/CommandRunMapperMybatisTests.java`
- `.agents/skills/hwict-tests/SKILL.md`
