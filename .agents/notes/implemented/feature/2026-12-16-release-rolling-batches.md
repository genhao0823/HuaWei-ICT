# Agent 笔记：多节点滚动发布批次编排

状态：已实现

## 先说结论

多个目标节点上的同一服务现在可以创建一个滚动发布批次：中控按 `position` 顺序逐台调用既有 `ReleaseService.deploy`，第 1 台创建即派发，当前节点未终态时 `advance` 返回 409，只有当前节点健康后才派发下一台；任一节点失败、待核实或取消时批次自动停止为 `halted`，剩余节点标记 `cancelled` 且不再派发。同一服务同一投递链接同时只能有一个活动批次，`http` 与 `consumer` 两条链接可各自独立开批次；所有写操作继续受既有发布门禁和项目负责人/平台管理员权限约束。

## 问题

M3A 单节点发布链路已经具备架构预检、投递链接隔离、暂停、配置冻结、迁移兼容窗口、生产提升与一次性授权、依赖拨测和排空保护，但一个服务部署在多台目标节点时只能由调用方手工逐台发起 `ReleaseService.deploy` 并盯住每台结果。手工逐台操作无法保证顺序：上一台还在 `queued`/`applying` 就可能把下一台也派发出去；某台失败或超时转为 `uncertain` 后若继续推进，会把坏版本扩散到其余节点；同一服务还可能出现两个并行的相同链接批次。需要中控侧记录有序批次、在途判断、自动止损与可取消边界，同时不能复制一套发布门禁逻辑。

## 决策

- `V112__project_release_batches.sql` 创建 `project_release_batches`（批次冻结的制品、迁移阶段、配置版本、投递链接、状态与止损原因）和 `project_release_batch_targets`（节点 `position` 与每台目标状态/已派发 `release_id`/起止时间）。唯一键 `uk_release_batch_request (project_id, requested_by, request_id)` 承担幂等，`idx_release_batch_scope (project_id, environment, service, status, created_at)` 支持活动批次互斥与最近列表，`uk_release_batch_position (batch_id, position)` 保证顺序唯一。
- `ReleaseBatchService` 的全部写方法使用 `READ_COMMITTED`（读已提交隔离级别），与 `ReleaseService` 一致，避免嵌套调用时隔离级别冲突。`create` 与 `advance` 在权限校验后检查 `properties.getEngineering().isRecovery()`，恢复模式下直接 409 阻止新批次与新派发；`cancel` 不受恢复模式阻断，管理员在解除恢复前仍可取消活动批次并撤销 `queued`/`uncertain` 底层发布。`ReleaseService.cancel` 与 `setPaused` 保持原有可用语义，只读 `get`/`list` 只要求 `access.requireRead(project)`。`prod` 还要求平台管理员，与 `ReleaseService.requireRelease` 对齐。
- `create` 先校验环境、服务名、1–32 个正整数且不重复的节点、规范化 `migration`（缺省 `none`）与 `delivery`（缺省 `http`），校验项目权限与制品存在；随后按 `(project_id, requested_by, request_id)` 做幂等比对（环境、服务、制品、迁移、配置版本、链接与有序节点全部一致才返回既有批次，否则 409）。新批次在 `release_targets` 上加与 `ReleaseService` 相同顺序的作用域行锁来串行同一项目环境服务的创建，再检查同 `(project, environment, service, delivery)` 的活动批次（存在则 409 `BatchConflict(activeBatchId, "batch_already_active")`），并在写入任何行前预检全部目标节点仍分配给该项目环境且未删除（否则 403）。
- 批次写入后立即派发第 1 台：幂等请求号固定为 `UUID.nameUUIDFromBytes((batchId + ":" + serverId).getBytes(UTF_8))`，调用 `ReleaseService.deploy` 并传入批次冻结的制品、迁移、配置与链接。第 1 台遇到暂停、架构不符、缺少生产授权、排空、在途冲突或依赖未拨通时异常原样抛出，整个 `@Transactional` 事务回滚，不留空批次和目标行。
- `advance` 用 `FOR UPDATE` 锁定批次行并要求状态为 `active`；读取当前 `deploying` 目标并锁定其底层 `project_releases` 行取得状态。`queued`/`applying` 时抛 409 `TargetInflight(serverId, releaseId, releaseStatus, "target_release_inflight")`；`failed`/`uncertain`/`cancelled` 时把当前目标记为实际终态、剩余 `pending` 置 `cancelled`、批次置 `halted` 并写 `halt_reason="target_" + releaseStatus + ":server=" + serverId`，返回 200 收敛视图且不调用任何新发布。`healthy` 时更新当前目标为健康，取最小 `position` 的 `pending` 目标，先校验节点仍分配再以同一确定性请求号调用 `ReleaseService.deploy`；下一台被门禁拒绝时整笔回滚（当前目标的健康更新也不落库），管理员补授权或解除暂停后可再次 `advance`；无下一台时批次置 `completed`。
- `cancel` 同样锁定批次行：已 `cancelled` 幂等返回，`completed`/`halted` 返回 409。对当前 `deploying` 目标按底层发布状态处理：`queued`/`uncertain` 调用既有 `ReleaseService.cancel` 撤销并置目标 `cancelled`；`healthy` 保留目标为 `healthy`；`failed`/`cancelled` 记录实际状态；`applying` 表示节点已认领正在切换，不调用会冲突的 `ReleaseService.cancel`，只把当前目标与剩余 `pending` 置 `cancelled`，底层发布继续由节点回报收敛。批次置 `cancelled` 并写 `finished_at`。
- `Target` 视图通过 `LEFT JOIN project_releases` 实时返回 `releaseStatus` 与 `releaseGeneration`，不把发布状态另存一份在批次表，避免与 `ReleaseService` 的状态机分叉。Controller 只暴露 5 个简洁的 `@GetMapping`/`@PostMapping` 端点，兼容现有 OpenAPI 路径检查脚本。

### 正确做法

- 任何新节点派发都必须经过 `ReleaseService.deploy`，并传入批次冻结的制品、迁移声明、配置版本与投递链接；不要直接写 `project_releases` 绕过暂停、架构、生产授权、依赖拨测、排空或链接隔离门禁。
- 需要知道当前节点结果时读取 `project_releases.status`；状态为 `queued`/`applying` 时保持等待，`failed`/`uncertain`/`cancelled` 时立即止损并停止后续节点。
- 新增批次目标或推进逻辑时保持 `position` 排序与 `FOR UPDATE` 批次行锁，并把节点分配校验放在派发下一台之前。

### 不要这样做

- 不要在 `advance` 里先提交当前节点健康再单独派发下一台；下一台缺少生产授权或节点排空时，必须让整笔事务回滚，保留 `deploying` 等待补授权后重试。
- 不要让 `cancel` 在底层发布 `applying` 时调用 `ReleaseService.cancel` 或抛错阻断取消批次；节点已经认领并可能正在切流，只能停止推进后续节点并等待节点回执。
- 不要用同一 `delivery` 放行并行活动批次，也不要用 `http` 的活动批次阻止 `consumer` 批次：互斥键必须包含投递链接。

## 考虑过的备选方案

### 在批次内部重写一套发布校验和发布行写入

批次如果直接复制 `ReleaseService` 的暂停、架构、配置、迁移、生产授权、依赖拨测、排空和代次分配逻辑，短期看似少一层调用，但任何新门禁都要改两处，迟早出现批次绕过门禁或代次规则不一致。因此批次只保存顺序与冻结参数，所有派发都委托给既有 `ReleaseService.deploy`，撤销 queued/uncertain 发布也委托给 `ReleaseService.cancel`。

### 把底层发布状态复制进目标表由批次服务维护

目标表若另存一份发布状态，节点回执、超时扫描或人工核实改变 `project_releases` 后，目标表容易落后，列表也会显示错误结果。当前只在读取视图时 `LEFT JOIN project_releases` 实时取状态和代次；批次目标只记录自身顺序状态与派发过的 `release_id`。

### 只允许所有节点全部健康后一次性提交，或创建时把全部节点都派发

创建即派发全部节点会让坏版本同时扩散且破坏滚动语义；只记计划不派发第 1 台又会让调用方多一次调用并且要额外处理创建后失败回滚。当前选择创建即派发第 1 台并在同一事务内完成，任何门禁拒绝都不留空批次。

### 在批次取消时强制撤销 applying 发布

`ReleaseService.cancel` 明确拒绝 `applying`，因为节点可能已经切流，强制改状态会让节点回执与实际状态不一致。批次取消选择保留底层发布继续由节点回报收敛，只把目标与后续节点标为 `cancelled`。

## 后果

- 收益：多节点同服务发布有稳定的顺序、幂等和急停边界；失败或待核实不会扩散到剩余节点；生产授权、暂停、排空、依赖拨测、架构与配置/迁移门禁继续由唯一发布入口执行；`http` 与 `consumer` 链接互不阻塞。
- 代价：批次推进依赖节点回执后人工调用 `advance`，不是自动轮询推进；`applying` 状态下取消批次后底层发布仍会占用该链接直到节点回执，管理员需按既有发布流程核对；每个批次最多 32 台节点，创建和推进各多一次批次表与目标表读写。
- 需要重新评估的触发条件：若后续要求自动推进（无人工调用 `advance`）或取消 `applying` 发布，需要先明确节点回执竞态与链接占用语义，不能只在批次层放宽状态校验。

## 验证

在 `server/` 运行聚焦回归：

```sh
cd server && ./mvnw -B -ntp test -Dtest=ReleaseBatchTests,ReleaseServiceTests,ReleaseHoldTests,ReleaseAuthorizationTests,RollingUpgradeServiceTests,AppPropertiesTests -DargLine="-Djdk.attach.allowAttachSelf=true"
```

结果：58 项测试全部通过（`ReleaseBatchTests` 14 项覆盖 3 节点推进、在途 409、失败/超时审计、生产授权回滚与补签推进、活动批次互斥及两条链接、幂等重放、参数校验、未分配节点、取消、列表过滤与权限、恢复模式下 `create`/`advance` 拒绝且 `cancel` 可用；`ReleaseServiceTests` 20 项、`RollingUpgradeServiceTests` 4 项与 `AppPropertiesTests` 20 项保持通过）。

契约与文档检查：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

隔离 MySQL 8.4 用例 `ReleaseBatchMySqlValidationIT` 由 `RUN_MYSQL_VALIDATION_TESTS=true` 门控并已随 `test-compile` 编译；本机未启动验证库实例，不声称其已运行通过。详情见[开发日志](../../../../docs/logs/20261216-多节点滚动发布批次编排.md)与[开发计划](../../../../docs/plans/20261216-多节点滚动发布批次编排.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/release/ReleaseBatchService.java`
- `server/src/main/java/cloide/server/module/release/ReleaseBatchController.java`
- `server/src/main/java/cloide/server/module/release/ReleaseService.java`
- `server/src/main/java/cloide/server/config/AppProperties.java`
- `server/src/main/resources/db/migration/V112__project_release_batches.sql`
- `server/src/test/java/cloide/server/module/release/ReleaseBatchTests.java`
- `server/src/test/java/cloide/server/module/release/ReleaseBatchMySqlValidationIT.java`
- `docs/openapi/openapi-release.json`
- `docs/plans/20261216-多节点滚动发布批次编排.md`
- `docs/logs/20261216-多节点滚动发布批次编排.md`
