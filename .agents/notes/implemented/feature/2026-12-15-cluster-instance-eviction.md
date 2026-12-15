# Agent 笔记：失效中控实例清理

状态：已实现

## 先说结论

平台管理员可对已停止或心跳超出 45 秒新鲜窗口的非当前中控实例调用 `POST /api/admin/cluster/instances/{instanceId}/evict`：在同一事务内删除其遗留的 `node_connection_owners` 与 `node_dispatch_leases` 行、补记 `cluster_instances.stopped_at`，并写入 V108 `cluster_instance_evictions` 审计。按管理员与 requestId 幂等；当前实例、存活实例、未知实例和无效请求被拒绝。`GET /api/admin/cluster/evictions` 可查最近 50 条清理记录。

## 问题

实例异常退出后，连接归属/租约行可能留在数据库，直到节点重连或 30 秒租约自然到期；恢复/故障切换场景中管理员需要一个明确、可审计的动作释放失效实例残留，而不是只能等待或手工 SQL。误清理存活实例会中断仍有连接的实例，必须有新鲜心跳与当前实例保护。

## 决策

- 只允许管理员调用，且校验实例为 canonical UUID；当前实例 UUID 直接冲突，不提供自清理。
- 清理前锁住 `cluster_instances` 行并检查：`stopped_at` 非空或心跳为空/早于当前时刻 45 秒才允许；仍存活（未停止且心跳在窗口内）返回 409。
- 同一事务删除 `node_connection_owners WHERE instance_id=?` 与 `node_dispatch_leases WHERE holder=?`，将 `stopped_at` 用 `COALESCE` 补记清理时间；返回实际删除的归属与租约行数。
- V108 审计表按 `(actor_id, request_id)` 唯一，含事件 UUID、实例、操作者、删除行数、UTC 时间；同号重放返回原记录，同号不同实例冲突；不保存 Token 或会话 ID。记录列表按时间倒序最近 50 条。
- 清理不直接发网络关闭帧给其它实例；库内归属删除后，旧实例的 `owns`/`withOwnership` 查询会失败并在后续消息/心跳或轮询中关闭连接，且被清理实例本应已停止或过期。

## 考虑过的备选方案

- 自动定时删除心跳过期实例归属/租约：网络分区或短暂数据库停顿可能误删仍存活实例的持有行；保留管理员显式确认更安全。
- 清理只删租约不删连接归属：节点重连仍被旧归属阻塞，清理不完整；两者一起删除并在审计记录删除数量。
- 复用恢复账本字段：恢复账本只读；清理是显式写操作，需要单独管理员端点与幂等审计。
- 保存完整连接/会话标识用于审计：会话 ID 不是审计必需且可能扩大暴露；只记录实例 UUID 与行数。

## 后果

- 失效实例可被管理员立即清理，不必等待租约自然到期；真实节点仍需重新连接/认领才能恢复工作。
- 若误判存活实例（例如心跳因数据库故障长期未更新），清理会使其后续消息被拒；因此存活窗口与当前实例保护是必要约束。
- 真实双实例停机/接管演练仍未做；V108 增加新表和 OpenAPI 端点。

## 验证

H2 `ClusterInstanceRegistryTests` 覆盖存活/当前实例拒绝、失效清理、归属/租约删除、停止时间、幂等重放与冲突/404/400；隔离 MySQL `ClusterInstancesMySqlValidationIT` 覆盖 V1–V108、V108 列/索引与真实清理。详情见[开发日志](../../../../docs/logs/20261215-失效中控实例清理.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/ClusterInstanceRegistry.java`
- `server/src/main/java/cloide/server/module/system/ClusterInstanceController.java`
- `server/src/main/resources/db/migration/V108__cluster_instance_evictions.sql`
- `server/src/test/java/cloide/server/module/system/ClusterInstanceRegistryTests.java`
- `server/src/test/java/cloide/server/module/system/ClusterInstancesMySqlValidationIT.java`
- `docs/openapi/openapi-system.json`
- `docs/openapi/README.md`
- `docs/tech-summary/database-design.md`
