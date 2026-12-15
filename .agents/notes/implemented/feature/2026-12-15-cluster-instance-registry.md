# Agent 笔记：中控实例登记与心跳

状态：已实现

## 先说结论

每个中控 JVM 现在有稳定的 `ClusterInstanceIdentity` UUID，并写入 `cluster_instances`（启动、周期心跳、正常停止时间）。连接归属的 `instance_id` 和派发租约的 `holder` 在 Spring 装配时使用同一个 UUID。平台管理员可通过 `GET /api/admin/cluster/instances` 看最近实例的存活/停止状态、当前连接归属行数与未过期派发租约数，便于多实例故障核对。

## 问题

此前 `AgentConnectionOwnership` 与 `ProjectRunService` 各生成一个私有随机 UUID，二者无法关联为同一中控实例；也没有登记/心跳表，故障后管理端无法区分哪些实例仍存活、哪些是异常退出的遗留实例。恢复账本/归属记录里的 instance_id 缺少可解释的实例来源。

## 决策

- 新增 `ClusterInstanceIdentity` 组件，每个 JVM 生成一个 UUID；`AgentConnectionOwnership` 通过 `@Autowired` 双参构造器注入它，同时保留单参构造器给既有手工单测（两个手工实例仍各自随机，以测试过期持有者）。`ProjectRunService` 保持既有 5 参构造器不变，用 `@Autowired(required=false)` 方法注入身份，手工单测仍各自随机，保证“另一实例等待租约”测试有效。
- V107 新增 `cluster_instances(instance_id, started_at, heartbeat_at, stopped_at)`，`instance_id` 与归属/租约持有者一致；`heartbeat_at` 索引。
- `ClusterInstanceRegistry` 启动时幂等登记、每 10 秒更新心跳、停止后不再刷新；正常关闭写 `stopped_at`，异常退出保持为空。`live` 以“未停止且心跳在 45 秒窗口内”计算，超窗即视为不活跃。数据库不可用导致登记/心跳失败只告警，不阻止服务启动。
- 管理员接口只返回实例 UUID、三个 UTC 时间、`live`、当前匹配的连接归属行数和未过期租约行数；不返回节点 Token、会话 ID 或主机名，且无自动写入释放动作。
- 系统 OpenAPI 增加路径与 `ClusterInstance` schema；不修改既有连接/租约行为。

## 考虑过的备选方案

- 把实例 UUID 放静态全局常量：手工单测创建两个服务实例需要不同持有者，静态会破坏租约接管测试，且不易按进程隔离；用 Spring 单例组件 + 兼容构造器/方法注入更稳。
- 在 `cluster_instances` 保存节点/主机名：没有必要，实例 UUID 足以关联归属/租约；避免额外敏感信息。
- 自动清理停止或过期实例行：当前保留用于故障追溯；保留策略可后续按运维需要添加。
- 把实例列表塞进恢复账本：恢复账本聚焦恢复快照；实例心跳是运行期管理视图，独立管理员端点更清晰。

## 后果

- 多实例故障时管理员可看到旧实例已停止或心跳过期，以及它仍持有的归属/租约行数；真正接管仍由节点重连与租约到期逻辑执行。
- 心跳只反映数据库写入，不证明节点连接或业务可用；异常退出实例行会保留到手工清理。
- 真实双实例停止/接管演练仍未做；本改动增加了 V107 迁移和 OpenAPI 端点。

## 验证

H2 `ClusterInstanceRegistryTests` 覆盖登记/幂等、心跳/停止、存活窗口、计数、身份共享和权限；`AgentConnectionOwnershipTests` 与 `ProjectRunServiceTests` 回归通过；隔离 MySQL `ClusterInstancesMySqlValidationIT` 覆盖 V1–V107、真实表列/索引与读取。详情见[开发日志](../../../../docs/logs/20261215-中控实例登记与心跳.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/ClusterInstanceIdentity.java`
- `server/src/main/java/cloide/server/module/system/ClusterInstanceRegistry.java`
- `server/src/main/java/cloide/server/module/system/ClusterInstanceController.java`
- `server/src/main/resources/db/migration/V107__cluster_instances.sql`
- `server/src/main/java/cloide/server/websocket/AgentConnectionOwnership.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunService.java`
- `docs/openapi/openapi-system.json`
- `docs/tech-summary/database-design.md`
