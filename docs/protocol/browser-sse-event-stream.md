# 浏览器任务与发布实时 SSE 事件流协议

**版本**: 1.0
**日期**: 2026-12-16
**传输**: HTTP `text/event-stream`（Server-Sent Events，服务端向浏览器单向推送）

## 1. 范围与兼容边界

本协议覆盖作业运行、AI 编码任务和应用发布。既有 REST 详情、事件与日志轮询端点保持原样；SSE 只是同一份共享数据库记录的实时增量读取入口，不是新的事实源，也不替代节点作业协议。

| 资源 | 路径 | 事件序号 |
|---|---|---|
| 作业运行 | `GET /api/projects/{projectId}/runs/{jobId}/stream` | 事件和日志各有独立游标 |
| 编码任务 | `GET /api/projects/{projectId}/coding-tasks/{taskId}/stream` | `project_coding_events.seq` |
| 应用发布 | `GET /api/projects/{projectId}/environments/{environment}/releases/{releaseId}/stream` | `release_events.seq` |

路径变量遵循对应 REST 端点约束。`jobId`、`taskId` 和 `releaseId` 为 UUID，`environment` 只能是 `dev`、`test` 或 `prod`。三条路径都需要普通用户 Bearer JWT，不接受查询参数或 URL 中的长期凭据。

成功响应是 UTF-8 SSE 流，不是 `ApiResponse` 包裹的 JSON。响应含：

```text
Content-Type: text/event-stream
Cache-Control: no-cache, no-transform
X-Accel-Buffering: no
```

普通 `DispatcherType.REQUEST` 始终经过原认证与授权。对已建立连接的 `DispatcherType.ASYNC` 续接，Controller 只结束上一轮异步处理，不重新分配配额或新建订阅；普通调用方不能把 SSE 当作匿名 API。

## 2. 建流错误与配额

认证、项目只读权限、资源存在与归属、参数及连接配额全部在创建 `SseEmitter` 前检查。失败时返回既有 JSON 错误信封 `{code, message, data}`，不开启事件流：

| HTTP | 业务码 | 场景 |
|---|---|---|
| 400 | 40002 | 游标、路径变量或查询参数非法 |
| 401 | 40100 | 匿名、无效 JWT、审核未通过或已被拒绝 |
| 403 | 40300 | 通过认证后的业务权限检查拒绝 |
| 404 | 40400 | 项目或资源不存在、跨项目、普通用户不是项目成员 |
| 429 | 42910 | 本实例全局或该用户活跃 SSE 连接达到配额 |

默认单实例全局上限 128，单用户上限 8。HTTP 429 不约定 `Retry-After`；既有连接正常结束、撤权、错误或应用停止会释放槽位，调用方可以在仍有业务权限时重试。

## 3. 游标与断点续读

### 3.1 作业双游标

作业的事件序号和日志序号互不相关，必须分别续读：

```text
GET /api/projects/7/runs/{jobId}/stream?afterEventSeq=4&afterLogSeq=9
Last-Event-ID: e:5,l:8
```

上行游标格式固定为 `e:<eventSeq>,l:<logSeq>`，两个分量都不能为负。若 header 合法，服务端分别取 `max(afterEventSeq, header.eventSeq)` 和 `max(afterLogSeq, header.logSeq)`；上例生效游标为 `e:5,l:9`。格式错误、负号、缺失任一分量、空白后缀或超出对应整数范围均返回 40002。

作业状态事件帧：

```text
event: run.event
id: e:5,l:9
data: {"seq":5,"kind":"running","detail":"","recorded_at":"2026-12-16T12:00:00Z"}
```

日志帧：

```text
event: run.log
id: e:5,l:10
data: {"seq":10,"text":"compile finished"}
```

每批先查最多 64 条事件、再查最多 64 条日志。事件帧中的日志分量只表示此前已经发出的日志，日志帧中的事件分量只表示此前已经发出的事件。终态为 `succeeded`、`failed`、`cancelled` 或 `uncertain`；只有剩余事件和日志都追平后才发：

```text
event: run.terminal
id: e:6,l:11
data: {"job_id":"<jobId>","project_id":7,"status":"succeeded"}
```

`run.terminal` 的实际 data 是完整 `ProjectRun` 公开摘要，字段命名与该资源既有 JSON 序列化一致。

### 3.2 编码单游标

`after` 是非负 32 位整数。合法 `Last-Event-ID` 也是非负十进制整数，服务端取 `max(after, lastEventId)`。非法格式和溢出返回 40002。

```text
event: coding.event
id: 3
data: {"seq":3,"event":{"type":"approval"}}
```

后续可以继续推送 `change`、`text`、`declined`、`patch`、`finished` 等已保存在 `project_coding_events` 的载荷。任务状态为 `ready_for_review`、`failed`、`cancelled` 或 `uncertain`，且游标已追平任务 `last_seq` 时，发送 `coding.terminal`，data 为任务公开摘要，然后关闭。

### 3.3 发布单游标

`after` 与合法 `Last-Event-ID` 为非负 64 位整数，服务端取两者的较大值。发布序号由共享数据库全局分配，用户不能假定每条发布从 1 开始。

```text
event: release.event
id: 42
data: {"seq":42,"status":"applying","actorType":"system"}
```

`queued` 和 `applying` 保持连接；`healthy`、`failed`、`cancelled`、`uncertain` 或其它非活动状态在事件追平后发送 `release.terminal`，data 为发布公开摘要，然后关闭。

显式传入超过当前最大值的游标不会回退，也不会清空游标；服务端只发送以后出现的更大序号。若用户确实需要从头补读，应显式使用 0。

## 4. 心跳、权限撤销与限时重连

默认每 500ms 增量读取一次，间隔由 `cloide.sse.poll-interval-ms` 配置。连续空闲 15 秒发送注释：

```text
: heartbeat

```

注释没有事件名和 `id`，不推进游标，也不会触发普通 `message` 回调。代理和浏览器应按注释处理，不能把它解析为业务数据。

每个读取周期都按已认证用户 ID 回查数据库，核验用户仍存在、审核为 approved、角色有效，并且仍为平台管理员或该项目成员。成员撤权、用户删除或审核拒绝后的下一轮立即发送：

```text
event: revoked
data: {"reason":"access_revoked"}

```

`revoked` 不带新游标。发送后服务端关闭流，客户端应停止无关重试并重新取得授权；已经建立的 HTTP 200 不会再变成 JSON 401/403/404。数据异常关闭连接时同样不会公开 SQL、异常详情或凭据。

单连接默认最长 300 秒。达到期限且没有待发的终态结果时发送最后游标：

```text
event: reconnect
id: e:6,l:11
data: {"cursor":"e:6,l:11"}

```

服务端随后正常完成，不发送 Servlet 超时异常。浏览器的标准自动重连会携带最后 `Last-Event-ID`；客户端也可以读取 `data.cursor` 手工续接。编码与发布使用对应的单个十进制游标。收到终态后，客户端应按业务流程关闭自己的 `EventSource`，避免无意义地重复订阅已终态资源。

## 5. 多实例与代理部署边界

每个实例独立限制自己的并发连接，但事件和日志都从共享 MySQL 表读取。实例 A 建立的订阅可以收到实例 B 已提交的行，不依赖单机内存事件总线。若多实例位于负载均衡后，平台全局限额是各实例 `max-concurrent` 之和，而不是某个共享原子计数；需要严格全站总额时应在入口层另设配额。

Nginx 必须允许 `X-Accel-Buffering: no` 生效，或显式配置 `proxy_buffering off`；工作时间要覆盖 `max-duration-seconds`，同时不能压缩、缓存或把整块响应聚合到连接结束。SSE 不提供应用层双向 ACK，客户端以实际收到的最后 `id` 做至少一次续读，必要时应按游标去重。

本机 MockMvc 与 H2 测试验证 Controller、过滤器链、真实 SQL 游标路径、异步完成和撤权关闭，不等于真实 Nginx、公网 TLS、慢客户端背压、TCP half-open 或多实例联合部署验收。上述项目需要在真实部署环境另行验证。

## 6. 配置

| `application.yml` 配置 | 默认值 | 环境变量 | 说明 |
|---|---:|---|---|
| `cloide.sse.max-concurrent` | 128 | `SSE_MAX_CONCURRENT` | 单实例全局活跃 SSE 槽位 |
| `cloide.sse.max-per-user` | 8 | `SSE_MAX_PER_USER` | 单实例每用户槽位 |
| `cloide.sse.poll-interval-ms` | 500 | `SSE_POLL_INTERVAL_MS` | 数据库增量拉取间隔 |
| `cloide.sse.heartbeat-interval-seconds` | 15 | `SSE_HEARTBEAT_INTERVAL_SECONDS` | 空闲注释心跳间隔 |
| `cloide.sse.max-duration-seconds` | 300 | `SSE_MAX_DURATION_SECONDS` | 单次连接主动重连期限 |
