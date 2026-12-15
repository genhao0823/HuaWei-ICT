# Agent 笔记：项目环境未终态作业配额

状态：已实现

## 先说结论

一个项目的一个环境里，未结束的测试作业有数量上限。达到上限后，新的测试作业请求返回 `40917`，已有作业不受影响。上限记在 `project_job_quotas` 里，按项目和环境分别设置；没有设置过的环境使用平台默认值。项目负责人和平台管理员可以读取和修改，普通成员只能读取。

这个上限管的是排队，不是取消：把上限调小不会取消已经排队的作业，只是暂时不接收新的。合并后自动重测撞到上限时，合并运行继续保持 `queued`，由对账器等配额腾出来后补派发。

## 问题

同一环境的测试作业虽然按创建顺序一笔一笔派发，但排队没有边界。开发者、AI 任务或合并重测可以不断往一个环境里塞测试作业，队列会一直变长，早先的作业也会等到 30 分钟截止后被超时扫描取消。节点离线时这个问题更明显。

## 决策

- 配额按项目 + 环境记录，表 `project_job_quotas` 以 `(project_id, environment)` 为主键，存上限、最后修改人和修改时间（UTC）。环境值沿用节点分配表的 `dev`、`test`、`prod`。
- 未终态作业指 `queued`、`dispatched`、`running`、`cancelling` 四种状态。终态 `succeeded`、`failed`、`cancelled`、`uncertain` 不占配额。
- 没写过配额行的环境使用 `ProjectRun.OPEN_QUOTA`（4），接口返回 `source=default` 且 `updated_by`、`updated_at` 为空；写过之后 `source=custom`。`ProjectRun.MAX_QUOTA`（32）是允许设置的最高值，超过或小于 1 都按请求参数错误处理。
- 创建作业时先解析目标节点所属环境，再锁住这个环境中全部分配的 `project_nodes` 行（按 `server_id` 排序），然后才查幂等重放、数未终态作业、读配额。满了就抛 `ErrorCode.JOB_QUOTA_REACHED`（40917，HTTP 409）。
- 幂等重放优先于配额判断：同一个请求号再次到达时返回原作业，即使当前已经满额。重放查询和计数都使用锁定读，保证并发事务里也能看到刚提交的作业。
- 只锁目标节点不够：同一环境的两个节点并发创建时，各自只锁自己就会同时数到 0 并一起放进来。锁住整个环境的所有节点分配，使同一环境的新建作业串行；不同环境互不阻塞。加锁后的计数用当前读（`FOR UPDATE` 取未终态行再计数），因为 MySQL 默认 REPEATABLE READ 的一致性读快照可能在等锁之前就建立了。
- 配额读取权限与项目读权限相同；修改只允许项目负责人和平台管理员，跨项目访问和不存在项目一样返回 404。数值没有变化时保留原来的修改人和修改时间。
- 合并重测被配额拒绝时，`MergeBuildService` 不把合并运行置为 `paused`，而是保留 `queued` 并记录 `last_error=job_quota_reached`，由 `MergeRunReconciler` 的补派发阶段重试；成功派出作业后清掉这个错误标记，其它回退痕迹（如 `source_sync_failed`）保持原样。

## 考虑过的备选方案

- 只设一个全局上限：不能按环境区分，测试环境排队和开发环境排队会互相影响。
- 只锁目标节点：同环境多节点并发创建时会被各自放行，上限形同虚设。
- 只锁配额行：一个环境很多作业创建时都会抢同一行，且没有配额行时没有锁；同时仍需要保证计数和插入的先后。锁节点分配行复用了工程作业已有的独占分配语义。
- 把上限调小时自动取消超出的排队作业：用户还没开始跑的作业会无声消失，取消应有明确归属和原因。
- 配额满返回 429 限流：客户端会按重试处理，但这是项目负责人设定的队列上限，属于冲突而不是瞬时速率限制，所以用 409 段错误码。
- 把默认上限做成配置项：当前先作为代码常量，避免再增加一份需要在部署手册和测试里同步的配置。

## 后果

- 一个环境最多同时存在 `max_open` 笔未终态测试作业；把上限调小后 `open` 可以暂时大于 `max_open`，直到已有作业结束，接口如实返回两个数。
- V76 之前创建、`environment` 为空的旧作业不参与任何环境配额计数。
- 节点排空、发布、编码任务和中间件操作不走这套配额；配额只管项目测试作业。
- 合并重测在配额期间可能保持 `queued` 几分钟，重试间隔受对账周期和 `STALE_QUEUED` 影响。
- 并发不超发依赖 MySQL 事务里的锁定读；本机没有可用的隔离 MySQL，真实 MySQL 的并发用例放在 `ProjectRunMySqlValidationIT`，由 CI 的 MySQL 集成测试门禁执行。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test
```

2026-12-15 全量 1252 项通过，0 失败、0 错误、0 跳过。MySQL 集成测试未在本机运行。契约与文档检查：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

## 适用范围

- `server/src/main/java/cloide/server/module/job/JobQuota.java`
- `server/src/main/java/cloide/server/module/job/JobQuotaController.java`
- `server/src/main/java/cloide/server/module/job/ProjectRun.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunStore.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunService.java`
- `server/src/main/java/cloide/server/module/repository/MergeBuildService.java`
- `server/src/main/java/cloide/server/common/ErrorCode.java`
- `server/src/main/resources/db/migration/V88__project_job_quotas.sql`
- `docs/openapi/openapi-job.json`
