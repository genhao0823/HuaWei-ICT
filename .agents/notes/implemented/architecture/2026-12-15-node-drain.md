# Agent 笔记：节点排空

状态：已实现

## 先说结论

平台管理员可以把一台节点标成排空。已经开始的发布、作业、编码、中间件操作、源码同步和连接检查可以做完。新的不再派到这台机器。排空记在单独的 `server_drains` 表，不改节点登记。停止排空删掉这一行，节点重新接受新工作。

## 问题

腾出一台节点时，如果只是不再分配新项目，已经排队的发布和作业仍会在节点回来时被领走。如果把进行中的切换也取消，节点上已经换到一半的版本就没有回报。

## 决策

排空一行只记节点、发起人和开始时间。同一节点再点一次开始，保留第一次的时间和发起人。节点不存在或已删除时拒绝。只有平台管理员可以开始、停止和查看。

新的发布和回滚在增加代次之前看到排空就拒绝，原因是 `node_draining`。同一请求的重放仍返回已经创建的发布，不经过这道门。

还没被节点领走的发布，在下一次认领时取消，证据写「节点正在排空」。已经是 `applying` 的发布继续返回给节点，让这次切换做完。

还没派发的作业、还没开始的编码任务、还在排队的中间件操作、还没出包的源码同步、还在排队的连接检查，各自记为 `cancelled`，原因是 `node_draining`。已经派发、正在跑或已被节点接收的，仍按原来的编号重投。一次轮询只取消一笔排队工作。

连接检查的 `cancelled` 不是拨测失败。依赖门只把成功和失败当结果，取消的检查仍是未核实，不会被当成拨不通。

## 考虑过的备选方案

- 只在发布创建时拒绝，认领仍把排队发布交给节点。排队行会一直占着这条链接，节点排空了也领不走。
- 在 `servers` 上加一列。节点登记的插入按列位置写，加列会改到所有登记路径。
- 排空时把已经 `applying` 的发布也取消。节点可能已经换了版本，中控却记成没换。
- 允许往正在排空的节点做回滚。回滚也是一次新的切换，会把新工作送回去。
- 把没人认领的发布改成 `uncertain`。那表示外部效果说不清，而且链接仍被占住。

## 后果

管理员可以先排空，再等进行中的工作结束，最后把节点移出环境。代价是工作区打开和旧的命令域这次不看排空，已经打开的会话不会因为排空被关掉。滚动升级还没有做（作业配额见 [项目环境未终态作业配额](../../../../docs/plans/20261215-项目环境作业配额.md)，制品保留见 [项目制品保留策略](../../../../docs/plans/20261215-制品保留策略.md)）。现场还没有在一台正在切流的节点上观察过。

晚到的连接检查回执仍可以覆盖已经取消的排队行。节点如果已经拨过，结果仍然算数。

## 验证

2026-12-15 05:16（Asia/Shanghai）在 `server/` 运行：

```sh
sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests#drainingNodeRefusesNewGenerationsAndLetsAnApplyingReleaseFinish,ProjectRunServiceTests#drainingNodeCancelsAQueuedJobAndKeepsRedispatchingOneAlreadyStarted,CodingServiceTests#drainingNodeDoesNotStartAQueuedTaskAndKeepsARunningOne,MiddlewarePostgresTests#drainingNodeCancelsAQueuedOperationAndStillDispatchesAnAcceptedOne,OperationsTests#drainingNodeDoesNotHandOutAQueuedConnectionCheck,ServerDrainServiceTests,ServerControllerTests#drainRequiresAdminAndReturnsTheRecord test
```

这 7 项通过。源码同步用例在 05:17 把测试进程的 `user.home` 指到空目录后通过；默认配置下它和其余 `SourceSyncTests` 一样，在准备阶段被 `gpg.format=ssh` 拒绝。05:19 全量 1247 项，0 失败，23 项错误都是这一条。记录见 `docs/logs/20261215-节点排空.md`。

## 适用范围

- `server/src/main/java/cloide/server/module/server/service/ServerDrainService.java`
- `server/src/main/java/cloide/server/module/release/ReleaseService.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunService.java`
- `server/src/main/java/cloide/server/module/coding/CodingService.java`
- `server/src/main/java/cloide/server/module/middleware/MiddlewareService.java`
- `server/src/main/java/cloide/server/module/repository/SourceSyncService.java`
- `server/src/main/java/cloide/server/module/operations/ConnectionCheckService.java`
- `server/src/main/resources/db/migration/V87__server_drains.sql`
