# Agent 笔记：企业项目的成员与节点访问范围

状态：已实现

## 先说结论

项目所有者管理成员，平台管理员把节点分配给项目环境。项目的开发与测试环境可以接收测试作业。升级现有安装时先复核旧节点归属。

## 问题

原管理接口以企业全局节点目录工作，成员分组后仍须处理旧监控订阅和既有客户端。

## 决策

项目查询与作业接口校验用户所属项目；同一节点同时只分配给一个项目环境。历史节点迁入单独项目的生产环境，管理员按实际用途重新分配。企业安装模板启用 PROJECT_ISOLATION_ENABLED，将全局管理和旧 Monitor 订阅限制给管理员，并周期复核已建立订阅。无 SSH 的节点通过短时登记令牌兑换独立身份。

后台步骤没有登录主体。调度线程和节点回调里需要知道「替谁做事」的，用保存的发起人调 `ProjectAccess.canRun(userId, projectId, serverId)` 重新查询成员、审核状态和节点分配。作业派发、编码任务、工作区和源码同步都这样做。源码同步在出包、派发、领授权、取分段四步都查，不通过就作废同步。

不要在后台线程上调用 `requireRead` 这类从登录态取当前用户的方法，它在那里必然返回未授权。没有发起人概念的纯读取，用不依赖登录主体的包私有方法，例如 `SourceIdentityService.loadSnapshot`。

审核可以撤回，停用复用审核状态。管理员可以把已通过审核的普通用户改回已拒绝，被拒绝的用户也可以重新通过审核；目标状态与当前状态相同时返回冲突。过滤器每个请求都回查审核状态，所以撤销审核立即让该用户的所有令牌失效，不需要新增字段或接口。平台没有单独的禁用状态，界面上的「已拒绝」同时表示「待审核被拒」和「已停用」。

取消作业和取消编码任务只给发起人、项目负责人和平台管理员，两个模块用同一个口径（`ProjectRunService.cancel()` 对照 `CodingService.manageable()`）。能在节点上派发决定谁可以发起，不决定谁可以取消。其它开发者取消别人的作业或任务返回 403。编码任务进入 `cancelling` 后，已经记下的文件改动保留；节点不能再追加文件、补丁或文本，只能回执 `finished` 且 `status` 为 `cancelled`。已经派发的测试作业仍接受节点的真实终态回执，因为那次取消是在核实效果，不是改写已经发生的退出码。

成员授权变更另记只追加账本 `project_member_audit`，人工 `ProjectService` 与 OIDC 组同步在同一事务写入，负责人和平台管理员可按项目/成员游标读取，见[项目成员变更审计](../feature/2026-12-15-project-member-audit.md)。

## 考虑过的备选方案

自动依据节点名称推断项目会把历史机器错误授权给成员。直接移除旧入口会破坏仍依赖全局监控的既有客户端。

## 后果

管理员可以保留旧监控工具。升级时需要明确调整环境开关、成员和节点，普通成员使用项目范围的接口。

授权被撤销只挡住之后的新动作，已经下发到节点的内容不会因此回收。

停用生效靠每个请求回查数据库，不依赖令牌是否过期或登出。未启用 Redis 时登出不吊销令牌，所以管理员要让某个用户手里的令牌失效，目前只有撤销审核这一条途径。系统仍然没有删除用户、改密、改角色的接口。

开发者不能互相取消作业。合并构建替执行人创建的作业，取消权归执行人、项目负责人和平台管理员。发布的取消沿用发布权限，没有发起人校验。

## 验证

ProjectFlowTests 覆盖成员权限和节点归属，ProjectIsolationMonitorTests 核对旧订阅权限，[双机验收](../../../../docs/logs/20261112-中控与内网节点作业双机验收.md)覆盖一次性节点登记及测试节点分配。`SourceSyncTests` 覆盖节点被移出项目、发起人被移出项目、账号被拒绝审核之后同步被作废，以及调度线程上没有登录主体时准备任务仍可出包。`AdminUserReviewFlowTests` 用真实过滤器、控制器、服务和 Mapper XML 覆盖两种审核流转、停用后令牌返回 401 和批量拒绝；`AdminUserServiceTests` 覆盖流转规则；`UserMapperMybatisTests` 覆盖 `updateReviewStatus` 的 SQL 条件。`ProjectPermissionMatrixTests` 用真实的 `ProjectAccess` 按角色核对取消作业的结果，`ProjectRunServiceTests` 覆盖服务在什么情况下做负责人校验。2026-12-14 23:04（Asia/Shanghai）`CodingServiceTests` 5 项通过，其中取消后的新文件事件被拒绝，取消前的改动仍可读取。见[取消留痕计划](../../../../docs/plans/20261214-取消后保留已记下的改动.md)。

## 适用范围

适用于从 V37 升级的原部署、独立自托管的新安装、节点登记与按项目授权的 API。

- `server/src/main/java/cloide/server/module/project/service/ProjectAccess.java`
- `server/src/main/java/cloide/server/module/repository/SourceSyncService.java`
- `server/src/main/java/cloide/server/module/repository/SourceIdentityService.java`
- `server/src/main/java/cloide/server/module/admin/service/AdminUserServiceImpl.java`
- `server/src/main/resources/mapper/auth/UserMapper.xml`
- `server/src/main/java/cloide/server/module/job/ProjectRunService.java`
- `server/src/main/java/cloide/server/module/coding/CodingService.java`
