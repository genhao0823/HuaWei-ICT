# Agent 笔记：Agent 版本上报与滚动升级核对

状态：已实现

## 先说结论

Agent 在每次心跳中上报构建时注入的 `agent_version`，中控把最新合法值写入 `servers.agent_version`。滚动升级批次指定 `targetVersion` 时，`advance` 在当前节点无在途工作后还会核对节点最近心跳版本；不匹配（含尚未上报）返回 409 `node_version_mismatch`，保持排空并显示期望/实际版本。未指定目标版本的批次保持原行为。

## 问题

此前滚动升级的 `targetVersion` 只是记录标签，管理员在节点上替换 Agent 后即使忘记升级或升级错了版本，`advance` 也会把节点标成已升级并解除排空，无法从平台侧证明实际正在运行的 Agent 版本。节点可能没有作业执行器，不能只依赖 `job.ready` 的能力上报；需要走所有 Agent 都会发送的心跳。

## 决策

- Go Agent 增加包级变量 `main.version`（默认 `dev`），发布用 `-ldflags "-X main.version=$version"` 注入；启动日志打印版本。`wsclient.HeartbeatPayload` 增加可选 `agent_version,omitempty`，主程序通过 `WithAgentVersion(version)` 放进已有心跳载荷；旧 Agent 省略字段保持兼容。
- 服务端 `AgentHeartbeatPayload` 增加可选 `agent_version`。`AgentHeartbeatServiceImpl` 只在前缀/字符集/长度符合 `[A-Za-z0-9][A-Za-z0-9._+-]{0,63}` 时更新 `agents` 版本；非法值忽略。版本更新与投递统计分开判断，只有版本时不会用 null 覆盖原有投递统计。
- V99 在 `servers` 增加可空 `agent_version VARCHAR(64)`。`ServerMapper.updateAgentVersion` 只在值变化时改行，避免每 30 秒心跳重复写。
- 滚动升级查询节点时左连接 `servers` 取 `agent_version`，`Node` 返回 `agentVersion` 供管理员查看。`advance` 先检查在途工作，再检查 `targetVersion`：非空且与节点上报版本不相等（含 null）即返回 409，数据为 `NodeVersion(serverId, expectedVersion, actualVersion, reason="node_version_mismatch")`，不解除排空、不推进。未指定 `targetVersion` 的历史行为不变。
- 目标版本与上报版本按字节精确匹配，不推断 `v` 前缀或语义版本大小；管理员创建批次时填写的标签应与发布注入版本一致。

## 考虑过的备选方案

- 把版本放进 `job.ready` capabilities：没有配置作业清单的节点不会发送，滚动升级可能覆盖不到；心跳是所有 Agent 的既有通道。
- 每次心跳都写数据库：会产生高频无意义写；SQL 增加变化判断，服务端不比较当前值。
- 接受非法或超长版本并截断：可能制造误导性的匹配；直接忽略非法值，保留上一次合法版本。
- 自动下载/安装新二进制：节点权限和服务管理器由现场决定，不在中控范围；版本上报只提高确认门槛。
- 强制所有批次必须有 `targetVersion`：会破坏已有调用方和未指定版本的批次；仅非空时校验。

## 后果

- 管理员能从滚动升级响应中看到每个节点最近上报版本；目标版本不匹配时升级推进被 409 拦下，排空保持。
- 版本只反映 Agent 进程启动时注入的值，不能证明磁盘上的二进制文件与运行进程一致；真实节点仍需管理员替换并重启。
- 旧版本 Agent 不上报版本时，指定 `targetVersion` 的批次无法推进；需要先升级 Agent 或创建不带目标版本的批次。
- 真实节点替换与滚动演练仍待做。

## 验证

Go `internal/wsclient` 心跳测试验证版本序列化与空值省略；`AgentHeartbeatServiceTests` 覆盖版本落库、非法值忽略、只带版本不更新统计；`RollingUpgradeServiceTests` 覆盖版本不匹配阻塞、版本匹配推进及未指定目标版本兼容；隔离 MySQL 8.4 验证 V99 列与滚动升级 SQL。详情见[开发日志](../../../../docs/logs/20261215-Agent版本上报与滚动升级核对.md)。

## 适用范围

- `agent/cmd/cloide-agent/main.go`
- `agent/internal/wsclient/message.go`
- `server/src/main/java/cloide/server/websocket/AgentHeartbeatPayload.java`
- `server/src/main/java/cloide/server/websocket/AgentHeartbeatServiceImpl.java`
- `server/src/main/java/cloide/server/module/server/service/RollingUpgradeService.java`
- `server/src/main/resources/db/migration/V99__servers_agent_version.sql`
- `docs/openapi/openapi-server.json`
- `docs/protocol/websocket-protocol.md`
