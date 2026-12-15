# Agent 笔记：节点滚动升级批次

状态：已实现

## 先说结论

平台管理员可以把最多 32 台节点排成滚动升级批次。中控立即排空第一台；管理员确认它没有在途工作后调用 `advance`，中控把当前节点标成已升级、解除排空，再排空下一台，直到全部完成。`cancel` 解除当前排空并取消未开始节点，已升级的节点保持完成。升级二进制和 Agent 重启仍由节点管理员在排空窗口内执行。后续补充了 Agent 心跳版本上报：`targetVersion` 非空时 `advance` 还会核对节点最近上报版本，见[Agent 版本上报与滚动升级核对](../feature/2026-12-15-agent-version-rollout.md)。

## 问题

节点排空本身只解决一台节点。如果升级多台机器时管理员手工逐台排空和恢复，容易同时排空多台导致服务容量不足，也容易在仍有作业或发布切换时重启节点。需要一个中控侧的顺序记录、在途工作检查和可取消/可恢复的边界。

## 决策

- 表 `server_upgrade_rollouts` 保存批次（请求号、发起人、目标版本标签、active/completed/cancelled、起止时间）；`server_upgrade_rollout_nodes` 保存节点顺序和 pending/draining/upgraded/cancelled 状态。一个管理员同一请求号重放相同参数返回原批次，参数不同返回 409。
- 创建时按节点 ID 排序锁 `servers` 行，校验存在且未删除、ID 不重复、1–32 个；拒绝已在排空的节点或仍在其他活动批次 pending/draining 中的节点。不同节点集合的批次可以并行。
- 创建即调用 `ServerDrainService.start` 排空第一台并标 draining。`GET`/`list` 对当前 draining 节点实时计算在途数：发布 applying/uncertain、作业 dispatched/running/cancelling/uncertain、编码任务 running/awaiting_approval/cancelling/uncertain、中间件操作 accepted/uncertain、源码同步 preparing/transferring/verifying/cancelling/uncertain、连接检查 accepted；队列中未开始的工作不计入。
- `advance` 在当前节点有任何在途工作时返回 409 NodeBusy（reason `node_busy`），不推进顺序；清零后把当前节点标 upgraded、调用 `ServerDrainService.stop` 解除排空，再检查下一节点未被外部排空后标 draining 并 start；最后一台完成时批次变 completed。
- `cancel` 只处理 active 批次：解除 draining 节点排空并标 cancelled，pending 节点标 cancelled，已 upgraded 的节点不变；重复取消返回原结果，已完成批次取消返回 409。
- 所有路由 `/api/admin/rolling-upgrades` 由既有 `/api/admin/**` 平台管理员规则保护；服务层也调用 `ProjectAccess.requireAdmin`。

## 考虑过的备选方案

- 自动连续排空全部节点：会同时失去所有容量，破坏滚动升级语义。
- 在创建时不做在途检查，在 advance 时直接解除排空：可能重启仍有作业/发布的节点，让外部效果不确定。
- 自动执行 Agent 二进制升级：节点离线安装方式、服务管理器和权限由现场决定；平台只编排排空与确认，真实替换由管理员执行。
- 用批次表替代 `server_drains`：其他派发入口都读取 `server_drains`；批次通过 `ServerDrainService` 复用同一排空状态，不增加第二套判断。
- 禁止不同节点并行批次：按业务需要允许不同节点集合的批次并行，只阻止同一节点同时出现在两个活动批次。

## 后果

- 管理员有可查询、可重放的滚动升级记录，当前节点有在途工作时会被 409 拦下并给出计数。
- `targetVersion` 在本笔记首次落地的版本中只是记录标签；后续[Agent 版本上报与滚动升级核对](../feature/2026-12-15-agent-version-rollout.md)补充了心跳 `agent_version` 上报与 `advance` 版本校验，未指定目标版本的批次保持兼容。
- 队列中尚未开始的工作不阻塞“无在途”，解除排空后可能继续被派发；如需阻止应在排空窗口内由节点轮询取消或人工取消。
- 已升级节点即使批次取消也保持解除排空状态；未开始节点取消后恢复非排空。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=RollingUpgradeServiceTests,ServerDrainServiceTests
```

覆盖顺序排空、在途作业/连接检查阻塞与计数、推进到完成、取消并恢复当前排空、重放/参数冲突、活动批次同节点冲突、预排空/不存在/重复/非法节点校验和列表过滤。隔离 MySQL 8.4 上已通过 V1–V95 迁移与批次顺序用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/server/service/RollingUpgradeService.java`
- `server/src/main/java/cloide/server/module/server/controller/RollingUpgradeController.java`
- `server/src/main/resources/db/migration/V95__server_upgrade_rollouts.sql`
- `docs/openapi/openapi-server.json`
