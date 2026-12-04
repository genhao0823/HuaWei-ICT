# Agent 笔记：合并运行的中控对账（合并 SHA 重试确认与自动 A2 同步）

状态：已实现

## 先说结论

`MergeRunReconciler` 定时（默认 30 秒，`cloide.merge-build.reconcile-delay-ms`）对账 A4 合并运行。`awaiting_confirmation` 由中控按指数退避向 GitHub 查询 PR 的 `merge_commit_sha`，查到后与 webhook 补确认走同一路径；超过 10 次暂停为 `merge_sha_confirm_exhausted`。派发时目标节点没有该提交的 ready 快照、节点声明 `source.sync.v1` 且目标 ref 在仓库来源策略允许清单内，运行先进入 `syncing`：中控把合并提交钉成 A1 快照并登记 A2 同步，同步 ready 后派发带快照的作业；同步失败或无法登记时回退为 A4 原行为（仓库名 + 合并 SHA），在 `last_error` 留痕。`queued` 却没有作业超过 2 分钟的运行会被补派发。Flyway **V63**。

## 问题

A4 只靠后续签名投递确认合并 SHA：payload 暂无 SHA 且中控在等待期间崩溃、GitHub 又不再重放时，运行会永远停在 `awaiting_confirmation`。另外没有 ready 快照时作业只能按仓库名拉代码，测试与制品无法引用 A1 不可变快照。

## 决策

- **GitHub 调用全部在事务外**：webhook 事务里不访问 GitHub，只把运行置为 `syncing`；对账器先查 GitHub / 解析提交树，再进入短事务加行锁复核状态后推进。
- **状态推进复用 `MergeBuildService`**：`confirmFromGitHub` 加行锁，策略已停用或版本已变则暂停为 `policy_changed`；`dispatchPending` 只接受无作业的 `queued`/`syncing`。作业幂等键仍是 `merge-run:{runId}`，任何重入都只有一份作业。
- **退避**：`30s × 2^(n-1)`，上限 30 分钟，10 次封顶；`confirm_attempts` 与 `next_attempt_at` 落库，崩溃重启后继续。
- **快照与同步**：已有同一提交、同一代次的快照直接复用；同步登记前锁住绑定代次（`lockActiveGeneration`），解绑或换代次时暂停为 `binding_inactive`。同节点同快照的未终态同步直接复用。
- **推进前复核**：`confirmFromGitHub` 与 `dispatchPending` 在行锁内复核策略（停用或换版本 → `policy_changed`）与绑定代次（解绑或换代 → `binding_inactive`）。
- **只暂停、不猜**：PR 404 → `pull_not_found`；GitHub 说未合并 → `pull_not_merged`。GitHub 读路径有最终一致性，先按退避重查共 3 次仍如此才暂停，交给人处理。
- **不依赖登录会话**：对账线程没有用户上下文，路径上只用不读会话的方法（`nodeSupports`、`activeBinding`、`currentPolicy`、`lockActiveGeneration`）；有用例让 `principal()` 抛异常仍能完成。
- **加锁顺序**：登记同步时先锁绑定代次行，再锁合并运行行。
- **恢复模式不推进**：`cloide.engineering.recovery=true`（`ENGINEERING_RECOVERY_MODE`，C1 旁路恢复时由 `recovery.env` 开启）下 `reconcile()` 直接返回。在企业对账确认前，不访问 GitHub、不登记同步、不补派发，与各节点通道暂停派发一致；关闭恢复模式后从落库的 `next_attempt_at` 继续。

### 正确做法

- 测试用本机回环 GitHub 夹具驱动对账器，直接调用 `reconcile()`，不要依赖定时器。
- 新增需要对账的状态时，同时更新 `due` 条件、`pause` 的状态集合和 OpenAPI `MergeEvidence.status` 描述。

### 不要这样做

- 不要在 webhook 事务或 `@Transactional` 方法里调用 GitHub。
- 不要绕过 `dispatchPending` 直接写 `project_runs`；幂等键只在 `dispatch` 里生成。
- 不要修改 V58 或 V62；对账列只由 V63 追加，且 V63 必须在 V62 之后合入。

## 考虑过的备选方案

### webhook 收到无 SHA 投递时同步调用 GitHub

实现简单，但会把出站依赖放进 webhook 事务，GitHub 慢或不可用时拖住投递处理；崩溃后仍无人重试。

### 失败后无限重试

能"最终"确认，但对永久性错误（PR 被删、仓库换绑）会无限消耗 GitHub 配额；改为封顶后暂停，由人处理。

## 后果

- 收益：中控崩溃不再让合并运行永久挂起；有同步能力的节点上，合并重测的作业与制品可以反查到 A1 快照。
- 代价：多一个定时任务，每轮最多处理 20 行 × 4 类；GitHub App 需要 `pull_requests:read` 与 `contents:read`。升级后已积压的 `awaiting_confirmation` 会在最初几轮被逐批确认并派发重测，受每轮 20 行与 30 秒周期限流。
- 不在本包：GitHub 完全没有投递（漏掉 webhook）时的补登记——运行从未建立，对账器无从发现；需要按仓库轮询已合并 PR，留待企业 Git 出口联调。
- 需要重新评估的触发条件：多实例中控同时运行对账器（当前靠行锁与条件更新保证不重复派发、尝试次数不重复计数，但各实例都会调用 GitHub；届时加 ShedLock 或分片），或企业 Git 出口限流。

## 验证

- `MergeRunReconcilerTests`（14 项）覆盖确认一次、退避后暂停、未合并与 404 重查后暂停、合并但暂无 SHA、策略停用、无会话时确认后进入同步并带快照派发、同步后带快照派发、同步期间策略停用或绑定换代暂停、同步失败回退、无法准备同步回退、节点无能力或 ref 不在允许清单时直接派发、queued 卡住补派发。
- `MergeRunReconcileMySqlValidationIT` 在隔离 MySQL 8.4 验证 V63 列、复合索引、到期筛选与退避更新。
- 日志：[开发日志](../../../../docs/logs/20261203-A4合并SHA重试确认与自动A2同步.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/MergeRunReconciler.java`
- `server/src/main/java/cloide/server/module/repository/MergeBuildService.java`
- `server/src/main/java/cloide/server/module/project/service/NodeCapabilities.java`
- `server/src/main/resources/db/migration/V63__merge_run_reconcile.sql`
- `docs/openapi/openapi-acceptance.json`（`MergeEvidence.status`）
