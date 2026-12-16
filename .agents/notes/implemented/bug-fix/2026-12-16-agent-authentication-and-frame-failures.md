# Agent 笔记：Agent 认证后置校验与业务帧故障隔离

状态：已实现

## 先说结论

Agent Token 校验通过并不等于连接已经可以处理业务：首次心跳和集群连接归属也确认成功前，任何失败都必须清除提前写入的认证态，返回 401 并以策略违规关闭；断连回调不能把从未成功上线的会话当成已认证节点标记离线。连接建立后，`job.*`、`source.sync.*` 等业务通道的数据库或其它运行时故障只返回关联原 `message_id` 的错误帧，不撕毁健康长连接；JSON 解析和树转换错误仍按坏帧关闭。开发者新增认证后置步骤或业务通道时必须沿用这两条边界。

## 问题

`AgentWebSocketHandler.authenticate()` 需要在首次心跳前把 `serverId` 和初始心跳时间写入会话，但旧实现同时把 `authenticated` 置为 true。管理员若在 Token 校验与首次心跳之间撤销 Token，心跳条件更新影响 0 行并抛出 `IllegalStateException`，顶层异常处理只留下一个已经认证、却未注册也没有有效凭据的会话；后续业务帧会绕过认证判断。

另一个问题来自顶层通用异常处理。已认证业务通道发生短暂数据库故障或空指针等非业务运行时异常时，旧代码返回 `BAD_REQUEST` 并以 `BAD_DATA` 关闭整条连接，连带中断指标、心跳和在线终端。协议损坏与服务内部故障的恢复动作不应相同。

## 决策

1. `AgentWebSocketSession.clearAuthentication()` 只在包内开放，清空 `authenticated`、`authenticating`、`serverId` 和 `lastHeartbeatAt`。`authenticate()` 捕获首次心跳、集群二次鉴权、归属申请及连接配额后置步骤的运行时失败，先清理认证态再继续抛出；首次心跳的 `IllegalStateException` 转成 `UNAUTHORIZED`，集群 `withOwnership` 返回 false 也走同一 401 路径。`connectionLimiter.authenticate()` 必须等到首次心跳与集群归属全部成功后再调用。
2. 业务帧外先保存已解析的 `AgentMessage`。已认证会话的非业务 `RuntimeException` 记录会话 ID、节点 ID、类型、消息 ID和异常类，不记录异常消息或业务载荷；`DataAccessException` 映射 `DATABASE_ERROR`，其它运行时异常映射 `INTERNAL_SERVER_ERROR`，响应携带原 `message_id` 且不关闭连接。
3. `JsonProcessingException` 先于通用运行时异常分支处理，始终维持 `BAD_REQUEST` 加 `CloseStatus.BAD_DATA`。未认证会话的未预期异常也不能留在待认证列表中，返回 `BAD_REQUEST` 并关闭。
4. `afterConnectionClosed()` 依赖清理后的 `authenticated=false` 跳过终端收口、离线写入和注册表删除；相关降级不通过扩大注册表状态或保留陈旧 `serverId` 来完成。

### 正确做法

新增 `middleware.example` 通道时，在中控内部捕获并处理可恢复的业务结果；未预期的数据库异常交给 Handler，让节点收到关联原消息的 `50001` 后重试。新增认证后的再次撤权检查时，失败必须先走 `clearAuthentication()`，不能只调用 `socket.close()` 后指望回调处理。

### 错误做法

不要让业务通道自行把 `DataAccessException` 当成 JSON 格式错误，也不要为保留会话而忽略未认证阶段的失败。前者会反复拆除健康连接，后者会留下 `authenticated=true` 的旁路会话。

## 考虑过的备选方案

- **所有异常都关闭 WebSocket**：被否。实现简单，但一次短暂数据库故障会中断同连接的全部长时间任务，恢复成本和广播式断连影响都过大。
- **所有已认证异常都静默吞掉**：被否。节点无法关联失败请求，也无法按数据库故障或内部故障选择重试；错误帧必须保留原消息 ID 和稳定错误码。
- **先认证，首次心跳失败时仅关闭而不清理**：被否。Mock、异步关闭延迟和真实关闭回调之间都可能有后续帧，关闭 Socket 不是认证状态清理的替代品。
- **把认证态延迟到首次心跳之后才写入**：本轮不采用。现有心跳与集群归属接口需要 `serverId` 和初始心跳时间，重排这些接口会扩大高风险范围；实际采用失败时完整清理的策略。

## 后果

- 收益：认证期撤权不会留下可处理业务帧的旁路会话；业务层瞬时故障不再中断健康 Agent 长连接；断开回调只对真实上线会话执行。
- 代价：Handler 需要保存已解析消息并区分协议异常、业务异常和未预期运行时异常。新增业务通道若直接抛出带敏感信息的异常，Handler 仍只记录异常类；调用方不能把敏感载荷偷偷放进响应错误消息。
- 边界：WebSocket 已经物理断开时无法发送错误帧，既有 `send()` 的 open 检查保持不变。集群归属记录的租约清理由注册表和实例失效治理负责，本项不把普通业务运行时异常扩展成集群拓扑变更。

## 验证

在 `server/` 使用 JDK 21 执行：

```powershell
.\mvnw.cmd -B -ntp test '-Dtest=AgentWebSocketHandlerTests' '-DargLine=-Djdk.attach.allowAttachSelf=true'
```

覆盖 Token 在首次心跳前撤销、集群归属失败、后续 `metrics.report` 不得复用旧认证态、断连回调不标记离线；`job.*` 数据库异常与 `source.sync.*` 普通运行时异常均不关闭且后续心跳可确认；已认证非法 JSON 仍以 `BAD_DATA` 关闭。超限帧和既有认证、心跳、指标、命令回执测试由 `AgentMessageRateLimiterTests`、`AppPropertiesTests` 与同 Handler 测试类共同回归。

## 适用范围

- `server/src/main/java/cloide/server/websocket/AgentWebSocketHandler.java`
- `server/src/main/java/cloide/server/websocket/AgentWebSocketSession.java`
- `server/src/main/java/cloide/server/websocket/AgentConnectionRegistry.java`
- `server/src/test/java/cloide/server/websocket/AgentWebSocketHandlerTests.java`
- [WebSocket 协议](../../../../docs/protocol/websocket-protocol.md)
- [附录 A 执行与 WS 审计加固日志](../../../../docs/logs/20261216-附录A执行与WS审计加固.md)
