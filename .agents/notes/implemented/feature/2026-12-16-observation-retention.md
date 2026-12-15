# Agent 笔记：项目运行观测保留策略

状态：已实现

## 先说结论

项目负责人或平台管理员现在可以按项目设置运行观测保留天数（1 到 3650 天）。超过期限的 `project_runtime_observations` 原始观测会被定时任务按主键游标有界分批清理；没有设置策略的项目不自动清理，诊断草案里已经冻结到 `project_alert_diagnoses.runtime_excerpt` 的摘录不受清理影响。

## 问题

节点持续上报错误率、消息积压和已脱敏节点日志到 `project_runtime_observations`，该表只有写入没有清理，长期运行会无限膨胀。告警诊断草案在起草时已经把当时的运行观测文本冻结进 `project_alert_diagnoses.runtime_excerpt`，所以清理原始观测行不会破坏已经生成的诊断证据；但不能为了清理而删除诊断草案表，也不能用无界的大事务一次删掉全部过期行。

## 决策

- `V113__project_observation_retentions.sql` 创建策略表 `project_observation_retentions(project_id PK, retention_days INT NOT NULL, updated_by BIGINT UNSIGNED NOT NULL, updated_at DATETIME(6) NOT NULL)`，没有行表示该项目不自动清理。保留天数范围 1–3650，非法值返回 40002。
- 权限与作业日志、制品保留策略保持一致：`get` 要求 `ProjectAccess.requireRead(project)`；`@Transactional set` 和 `clear` 要求 `requireOwner(project)`，平台管理员也可写。配置用 `INSERT ... ON DUPLICATE KEY UPDATE` 幂等写入，清除直接删除该项目的策略行并返回空策略。
- `cleanupExpired()` 是 `synchronized` 方法：先按 `project_id` 顺序扫描策略，跳过天数非法的行并记告警日志；对每个合法策略用 UTC 当前时间计算 `cutoff = now.minusDays(days)`，只挑选 `observed_at < cutoff` 的观测（等于截止时间的行保留）。
- 删除按项目与主键游标推进：每批 `SELECT id FROM project_runtime_observations WHERE project_id=? AND observed_at<? AND id>? ORDER BY id LIMIT 500`，然后按这批主键集合参数化 `DELETE ... WHERE project_id=? AND id IN (...)`；单项目单轮最多 20 批。这样既有界，也避免 MySQL 带子查询删除的限制，并在 H2（MySQL 模式）与 MySQL 8.4 上使用同一套 SQL。
- 清理只删除 `project_runtime_observations`，不读取也不修改 `project_alert_diagnoses`；已经冻结的诊断摘录与原始观测生命周期解耦。V113 另加索引 `idx_project_runtime_observations_retention (project_id, observed_at, id)`，让过期筛选和主键游标查询走索引。
- `ProjectObservationRetentionScheduler` 复用既有调度方式：`@Scheduled(cron = "${cloide.observations.cleanup-cron:0 45 3 * * ?}")`，默认配置在 `application.yml` 的 `cloide.observations.cleanup-cron`（可用 `CLOIDE_OBSERVATION_RETENTION_CLEANUP_CRON` 覆盖），异常只记日志，不中断后续调度。
- Controller 路径是 `/api/projects/{projectId}/observation-retention`，提供 `GET`/`PUT`/`DELETE`，请求体 `Update(@NotNull @Min(1) @Max(3650) Integer retentionDays)` 与服务层校验形成双重防线。

### 正确做法

- 需要新增清理过滤条件（例如按环境或节点清理）时，继续把条件放进每批 `SELECT id ... WHERE ... ORDER BY id LIMIT ?` 中，并保持主键游标推进。
- 清理后只报告策略数、实际清理的项目数与删除行数；需要保留的历史证据继续保存在诊断草案的 `runtime_excerpt` 里。
- 新增或调整项目级保留策略时，保持与 `RunLogRetentionService`/`ArtifactRetentionService` 相同的读写权限边界和 `ON DUPLICATE KEY UPDATE` 幂等语义。

### 不要这样做

- 不要顺手清理 `project_alert_diagnoses` 或改写其中的 `runtime_excerpt`：那是起草时冻结的证据文本，清理原始观测不应影响已生成草案。
- 不要用无 `LIMIT` 的单条 `DELETE WHERE observed_at < ?` 全量删除，也不要按 offset 分页或循环逐行删除；前者会形成长事务与全表锁，后者在大量过期数据下放大往返开销。
- 不要给未配置策略的项目套默认天数；升级后会悄悄删掉从未选择自动清理的项目的观测历史。
- 不要只在 Controller 校验天数而省略 Service 校验：Service 也被后台任务和测试直接调用，非法值必须返回统一的 40002。

## 考虑过的备选方案

### 在清理原始观测前检查诊断摘录是否引用 Observation ID

`project_alert_diagnoses.runtime_excerpt` 保存的是拼好的脱敏文本摘录，不是按 `observation_id` 的外键引用，而且草案一旦落库就应独立于原始观测存在。逐行解析摘录文本来保护原始观测既无稳定关联键，也会让清理变成对诊断表的扫描；因此直接约定原始观测可清理、冻结摘录不可变。

### 给所有项目设置平台默认保留天数

没有设置策略的项目如果按默认天数自动删除，会让从未选择清理的项目在升级后丢失历史观测，与作业日志和制品保留策略的“没有策略不清理”不一致。因此未配置的项目保持原样。

### 按时间分页逐行删除或单条带子查询 DELETE

按 `observed_at` offset 分页在删除过程中会跳行或重复扫描；带子查询的 `DELETE ... LIMIT` 在 MySQL 与 H2 上语义不一致且难以稳定控制批次。当前按主键游标先选 ID 再按 ID 集合删除，在两种数据库上都确定且每批有界。

### 一次性清理所有过期行并包在单个事务里

长期运行后过期行可能达到数十万，单事务删除会持有大量行锁并拉长复制延迟。每项目最多 20 批、每批 500 条的游标推进把单轮工作量限制在可控范围，剩余数据留给下一轮调度或再次执行；重复清理是幂等的。

## 后果

- 收益：`project_runtime_observations` 有了项目级可控的保留边界；单轮清理工作量和单条删除语句规模有界；诊断草案冻结的 `runtime_excerpt` 不因原始观测过期而丢失；权限与既有保留策略一致。
- 代价：单轮最多删除每项目 10000 条过期观测，积压超过上限时需要后续调度轮次继续清理；清理任务与调度共用单 JVM 内 `synchronized` 互斥，多实例部署时各实例都可能触发但删除语句幂等，未做跨实例清理锁；已冻结诊断摘录的生命周期仍需单独治理。
- 需要重新评估的触发条件：若未来要求多实例单轮只允许一个实例清理，或需要对诊断草案本身设置保留策略，应另立迁移与决策，而不是把诊断表混入本清理任务。

## 验证

在 `server/` 运行聚焦回归：

```sh
cd server && ./mvnw -B -ntp test -Dtest=ProjectObservationRetentionTests,OperationsTests,RunLogRetentionTests -DargLine="-Djdk.attach.allowAttachSelf=true"
```

结果：29 项通过（`ProjectObservationRetentionTests` 7 项、`OperationsTests` 22 项）；仓库没有名为 `RunLogRetentionTests` 的测试类。H2 用例覆盖未配置默认空策略、owner 设置/更新/清除、viewer 读与 viewer/developer 写 403、跨项目 404、未审核 403、未登录 401、非法天数值 400、过期观测精确删除、未过期与未配置项目保留、冻结诊断摘录保留、1200 行跨 3 批游标清理与清除策略后不再删除。

契约与文档检查：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

结果：20 / 20 份 OpenAPI 契约通过（`openapi-operations.json` 18 个端点）、61 篇 active 笔记通过、389 篇文档链接通过。

隔离 MySQL 8.4 用例 `ProjectObservationRetentionMySqlValidationIT` 由 `RUN_MYSQL_VALIDATION_TESTS=true` 门控并已随 `test-compile` 编译；本机未启动验证库实例，不声称其已运行通过。详情见[开发日志](../../../../docs/logs/20261216-运行观测数据保留清理策略.md)与[开发计划](../../../../docs/plans/20261216-运行观测数据保留清理策略.md)。

## 适用范围

- `server/src/main/resources/db/migration/V113__project_observation_retentions.sql`
- `server/src/main/java/cloide/server/module/operations/ProjectObservationRetentionService.java`
- `server/src/main/java/cloide/server/module/operations/ProjectObservationRetentionController.java`
- `server/src/main/java/cloide/server/scheduler/ProjectObservationRetentionScheduler.java`
- `server/src/main/resources/application.yml`
- `server/src/test/java/cloide/server/module/operations/ProjectObservationRetentionTests.java`
- `server/src/test/java/cloide/server/module/operations/ProjectObservationRetentionMySqlValidationIT.java`
- `docs/openapi/openapi-operations.json`
- `docs/plans/20261216-运行观测数据保留清理策略.md`
- `docs/logs/20261216-运行观测数据保留清理策略.md`
