# Agent 笔记：编码子任务权限收窄与继承

状态：已实现

## 先说结论

编码任务现在通过 `project_coding_tasks.parent_task_id` 组成父子树：创建子任务先锁父任务行，校验发起人、父任务开放状态、同项目节点、同一基准和最多 3 层嵌套，并默认继承父任务的 `mode`、`plan` 与基准来源。子任务权限只能沿父任务收窄（`build` < `guarded` < `yolo`，且 `plan_only=true` 严格于 `false`），试图放宽会被 403 拒绝并返回结构化原因。父任务取消时会级联收敛所有未终态后代并吊销子任务模型网关租约，节点轮询再兜底检查祖先状态，避免已取消父任务下继续派发或执行。

## 问题

编码任务拆成子任务后，如果不把子任务绑定到父任务，子任务可以自行选择更宽的权限模式、只读开关、目标节点或另一份仓库基准，从而绕过父任务已经接受的审批边界。另一个竞态是父任务取消与节点领取子任务同时发生：只依赖取消时的批量更新，可能仍有节点在父任务取消后领到已排队的子任务，或者继续给正在运行的子任务续租。平台还需要按父任务稳定查询直属子任务，同时保持既有顶层任务创建、8 参构造器和旧调用方不变。

## 决策

- `V111__coding_task_parent.sql` 只给 `project_coding_tasks` 增加可空 `parent_task_id CHAR(36)` 与 `(project_id, parent_task_id, created_at)` 索引 `idx_coding_parent`。父子关系由应用层维护，不增加外键；历史顶层任务该列为空，不回填父任务。
- `CodingController.Create` 把 `plan` 改为可空 `Boolean`，末尾增加可选 `UUID parentTaskId`，并保留 8 参重载构造器委托到 9 参主构造器，既有调用方无需改动。`CodingService.Task` 末尾增加可空 `parentTaskId`，并保留 16 参兼容构造器。`SELECT_TASK`、`row(...)` 与写入语句同步读写该列。
- 子任务创建规则集中在 `CodingService.create` 的子任务分支。先以 `FOR UPDATE` 锁定同项目父任务行（不存在返回 404）；父任务发起人或项目负责人以外的人返回 403；父任务不在 `queued`、`running`、`awaiting_approval` 时返回 409 `SubtaskGate(..., "parent_not_open")`。沿 `parent_task_id` 向上回溯祖先链并带环检测，父任务自身深度达到 3 时拒绝创建第 4 层，原因 `"subtask_depth_exceeded"`。
- 子任务必须使用与父任务相同的 `serverId`，否则返回 409 原因 `"parent_target_mismatch"`。请求同时省略 `snapshotId`、`repository`、`baseSha` 时继承父任务基准；父任务带快照时仍调用 `SourceBaselineService.resolve` 复核快照绑定和节点同步仍有效，无快照时沿用父任务的仓库与提交。显式传入任一基准字段时先正常解析，再逐项比对父任务的仓库、提交和（父任务非空时）快照，不一致返回 409 原因 `"parent_baseline_mismatch"`。
- 权限缺省继承父任务的 `mode` 与 `plan`。模式宽严固定为 `build=1 < guarded=2 < yolo=3`，只读开关 `true` 严格于 `false`。成功计算出的模式等级高于父任务时返回 403 `PermissionNarrowing(..., "mode_wider_than_parent")`；父任务只读而子任务试图可写时返回 403 `PermissionNarrowing(..., "plan_only_parent_forbids_write")`。顶层任务仍保持 `mode` 缺省 `build`、`plan` 缺省 `false`。
- 幂等重放沿用同一 `requestId` 的 `INSERT ... ON DUPLICATE KEY UPDATE` 加 `FOR UPDATE` 回读，并新增 `parentTaskId` 比对：同一请求切到另一个父任务返回 409。
- `cancel(projectId, id)` 锁定目标任务后，按 `parent_task_id` 逐层收集同项目所有后代，按 `task_id ASC` 排序逐个 `FOR UPDATE` 锁定再更新，避免与并发取消互相等待。`queued` 后代直接改 `cancelled`，`running` 与 `awaiting_approval` 后代改 `cancelling`，并对发生状态变更的后代调用 `ModelGatewayService.revokeTask(childId, "parent_cancelled")`。
- `poll` 在领取排队子任务、续租运行中子任务（含同进程丢失响应的恢复派发）时检查祖先链是否含有 `cancelling` 或 `cancelled` 祖先：待领取排队子任务直接改 `cancelled`、吊销租约原因 `"parent_cancelled"` 并返回 `idle`；运行中子任务改 `cancelling` 并返回 `cancel` 指令（`revoked=false`、`lastSeq` 为当前游标），不继续派发。
- `subtasks(projectId, parentTaskId)` 先 `requireRead` 再确认父任务存在（不存在 404），按 `created_at ASC, task_id ASC LIMIT 50` 只返回直属子任务。Controller 使用简洁的 `@GetMapping("/{taskId}/subtasks")`，与 `scripts/check-openapi.mjs` 的路径识别保持一致。

### 正确做法

- 需要新增子任务限制时，放在 `CodingService.create` 的父任务分支，并在构造 `SubtaskGate` 或 `PermissionNarrowing` 前完成归属、状态、深度、节点、基准和权限的确定性校验。
- 节点侧并发兜底放在 `CodingService.poll` 的领取与续租路径，调用 `cancelledAncestor(task)`，让祖先取消在节点下一次轮询时也能收敛，而不是只依赖 `cancel` 时的一次性批量更新。
- 新增任务查询或返回字段时同步更新 `SELECT_TASK`、`row(...)`、`CodingService.Task` 与 `docs/openapi/openapi-coding.json`；旧调用方通过兼容构造器继续编译。

### 不要这样做

- 不要让子任务在不提供快照时自行换另一个仓库或提交，也不要只比较 `baseSha` 而忽略父任务快照，否则子任务可以在同一提交号下切换到别的仓库绑定。
- 不要在取消父任务时按无序遍历或边查边更新后代，也不要用普通 `SELECT` 替代 `FOR UPDATE`；两层父子互相取消会留下状态不一致或死锁。
- 不要只靠 `cancel` 的级联更新来防止派发：节点可能在取消事务提交前后领取任务，必须保留 `poll` 祖先链检查作为竞态兜底。

## 考虑过的备选方案

### 为父子关系新建独立的关联表

独立表可以保存更多关系字段，但每次创建都要写两张表，查询直属子任务还需联合表，现有任务查询和审计路径都要改。当前只需要稳定的单父指针与按父查询索引，自引用 `parent_task_id` 加 `(project_id, parent_task_id, created_at)` 索引足够，迁移也只有一个 `ALTER TABLE` 和索引。

### 允许子任务显式选择不同节点或基准

子任务如果可换节点或换基准，父任务审批冻结的仓库、提交和节点就失去意义，也会让取消级联和租约吊销跨越不同目标。因此子任务只能继承或显式复述父任务基准；显式传入不一致字段直接 409，让调用方修正请求，而不是静默覆盖。

### 仅在大模型网关层截断子任务租约

网关租约只覆盖模型调用，不管任务状态、队列领取、事件回执和审批行为，也无法阻止子任务自行选择更宽模式或另一基准。权限与基准校验必须落在 `CodingService.create`，网关吊销只作为取消和收敛后的凭据清理。

## 后果

- 收益：子任务无法通过自选模式、基准或节点绕过父任务边界；父任务取消在不同节点轮询时序下最终都会收敛；直属子任务查询有确定性顺序和上限；旧调用方和顶层任务行为保持兼容。
- 代价：创建子任务会多一次父任务 `FOR UPDATE` 与祖先链读取，取消父任务会按后代数量逐行加锁更新并调用网关吊销；嵌套深度固定为 3，深层分解需求需要由前端或调用方拆成并列子任务。子任务权限只检查静态模式排序与 `plan_only`，不引入新的自定义角色或按路径授权。
- 需要重新评估的触发条件：如果未来要求子任务支持不同节点或独立基准，需要重新定义父任务冻结范围和级联取消语义，而不能仅放宽 `parent_baseline_mismatch` / `parent_target_mismatch` 校验。

## 验证

在 `server/` 运行聚焦回归：

```sh
cd server && ./mvnw -B -ntp test -Dtest=CodingSubtaskTests,CodingServiceTests,CodingBaselineTests,CodingApprovalExpiryTests -DargLine="-Djdk.attach.allowAttachSelf=true"
```

结果：23 项测试全部通过（`CodingSubtaskTests` 11 项，覆盖继承、收窄/放宽、发起人与负责人、父状态、节点/基准、深度、幂等重放、级联取消、poll 兜底与子任务列表；另三个既有编码测试共 12 项）。

契约与文档检查：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

隔离 MySQL 8.4 用例 `CodingSubtaskMySqlValidationIT` 由 `RUN_MYSQL_VALIDATION_TESTS=true` 门控，并已随 `test-compile` 编译；本机没有启动验证库实例，不声称其已运行通过。

## 适用范围

- `server/src/main/java/cloide/server/module/coding/CodingService.java`
- `server/src/main/java/cloide/server/module/coding/CodingController.java`
- `server/src/main/resources/db/migration/V111__coding_task_parent.sql`
- `server/src/test/java/cloide/server/module/coding/CodingSubtaskTests.java`
- `server/src/test/java/cloide/server/module/coding/CodingSubtaskMySqlValidationIT.java`
- `docs/openapi/openapi-coding.json`
- `docs/plans/20261216-编码子任务权限收窄与继承.md`
- `docs/logs/20261216-编码子任务权限收窄与继承.md`
