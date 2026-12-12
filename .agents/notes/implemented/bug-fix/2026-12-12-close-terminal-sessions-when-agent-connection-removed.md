# Agent 笔记：Agent 连接被服务端摘除时先收口终端会话

状态：已实现

## 先说结论

节点的令牌被撤销或节点被删除时，服务端会把该节点的 Agent 连接从注册表里摘掉并关闭。今后终端会话的收口由摘除连接的代码直接做，不依赖断连回调：浏览器会收到 `terminal.closed`，会话落库为 `error`。凡是新增服务端主动摘除 Agent 连接的入口，都要走注册表里这段收尾。只移除连接再关 socket，终端会话会一直停在 `open`。

## 问题

终端会话的路由绑定保存在内存里（`TerminalRelayRegistry`，按节点 ID 记录每个会话属于哪条浏览器连接）。收口由 `AgentWebSocketHandler.afterConnectionClosed` 调用 `closeAgentSessions` 完成，它第一行检查这条连接是否仍是注册表里该节点的当前连接，被替换的旧连接不允许收口。撤销令牌的提交回调（`revokeOnCommit`）先把连接从注册表里移除，再关闭 socket，于是回调里的检查不成立，直接返回。浏览器收不到 `terminal.closed`，数据库里的会话一直是 `open`，占用会话配额，直到每小时的清理任务。审计在真实环境实测，见[后端审计缺陷记录](../../../../docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md) #13。

## 决策

1. `TerminalRelayLifecycleService` 提供 `closeServerSessions(serverId)`：按节点收口，不检查当前连接。`closeAgentSessions` 保留给断连回调，它先检查当前连接再调用前者。
2. 注册表里摘除连接的两个入口（`revokeOnCommit` 的提交回调、`closeByServerId`）共用 `closeRemoved`：先摘除，再调用 `closeServerSessions`，最后关闭 socket。
3. 收口失败只记一条 warn 日志，socket 照样关闭。
4. 注册表用 `ObjectProvider` 延迟取 `TerminalRelayLifecycleService`。收口服务在构造上依赖注册表，反过来直接注入会形成构造环。

### 不要这样做

- 在摘除连接之前收口。收口到摘除之间新开的终端会绑到一条正在关闭的连接上，浏览器既收不到 `terminal.closed` 也得不到错误。先摘除，新开的终端找不到在线 Agent，得到 `40904 Agent offline`。
- 收口失败时跳过关闭 socket。令牌已经撤销，连接必须断。没收口的会话由每小时的终端清理任务处理。
- 把心跳超时那条路径改成先摘除。它走的是断连回调，必须趁连接仍是当前连接时先收口。

## 考虑过的备选方案

- 让断连回调无条件收口。回调对被替换的旧连接也会触发，无条件收口会关掉新连接正在服务的会话，所以回调里的检查必须保留。
- 收口前先给 Agent 发 `terminal.close`。Agent 断开时会自己关闭全部 PTY（`cloide-agent` 的断开处理调用 `CloseAll`），服务端不需要再通知。
- 新增专门的关闭原因，例如 `agent_revoked`。浏览器看到的现象和 Agent 断开相同，Agent 侧的集成用例也按 `agent_disconnected` 断言，沿用现有原因，不改契约。

## 后果

- 收益：撤销令牌或删除节点后，正在开着的终端立即收到 `terminal.closed`，会话状态变为 `error`，不再占用会话配额。
- 代价一：收口在事务提交之后的回调里执行，逐个通知浏览器并落库，撤销接口的耗时随该节点上打开的终端数量增加。
- 代价二：集群部署下，实例失去连接归属时由 `closeDisplacedSessions` 关闭 socket，那条路径没有改，仍可能留下未收口的会话。
- 代价三：数据库里节点仍是在线、注册表里已经没有连接的这个窗口里打开终端，会留下一条 `opening` 的会话记录和一条路由绑定，直到清理任务收口。这是修复前就有的行为，本条没有处理。

## 验证

- `./mvnw test -Dtest='TerminalRelayLifecycleServiceTests,AgentHeartbeatServiceTests,AgentWebSocketHandlerTests,AgentTokenServiceTests,ServerServiceTests'`：按节点收口不查当前连接，只影响目标节点；撤销的提交回调先收口再关闭 socket，断连回调幂等；收口失败仍然关闭连接。
- `./mvnw test -Dtest='CloideShellApplicationTests'`：完整 Spring 上下文能启动，注册表延迟取到的终端收口服务就是容器里的那个 Bean。

## 适用范围

- `server/src/main/java/cloide/server/websocket/AgentConnectionRegistry.java`
- `server/src/main/java/cloide/server/websocket/TerminalRelayLifecycleService.java`
- `server/src/main/java/cloide/server/websocket/AgentWebSocketHandler.java`
- `server/src/test/java/cloide/server/websocket/TerminalRelayLifecycleServiceTests.java`
