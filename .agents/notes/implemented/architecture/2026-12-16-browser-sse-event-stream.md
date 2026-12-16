# Agent 笔记：浏览器任务与发布的共享数据库 SSE 事件流

状态：已实现

## 先说结论

浏览器通过 Spring MVC `SseEmitter` 订阅作业、编码任务和发布；每个连接按共享 MySQL 游标补读，不使用单机内存事件总线。调度线程只保存用户和项目 ID，每轮都回查真实权限；连接配额、关闭原因和到期续接由 `ProjectEventStreamManager` 统一负责。以后新增同类订阅应在打开连接前验证资源，再提供有界数据库读取器，不能把 JWT 或登录态复制到后台线程。

## 问题

原有 REST 轮询能让用户查询任务，却不能及时展示日志、审批和最终结果。共享数据库已保存三类事件，但后台调度线程没有 `SecurityContext`，只校验建流时的一次权限会让被移出项目的成员继续通过旧连接读数据。

无限制长连接还会占用 Servlet 请求、数据库查询和调度线程。代理和普通 Spring Security 授权若未处理异步完成分派，也可能把正常 SSE 结束误判为无权限。

## 决策

- **共享数据库游标而不是进程内事件分发。** `project_runs`、`project_run_events`、`project_run_logs`、`project_coding_tasks`、`project_coding_events`、`project_releases` 和 `release_events` 仍是事实源。每类事件单批最多 64 条，只按 `seq > cursor ORDER BY seq` 读新增提交；不增加表、Maven 依赖或 WebFlux。
- **打开与存续是两次不同的安全检查。** Controller 先按 `ProjectAccess.requireRead(projectId)` 验证项目与资源归属，再申请并发槽和创建 `SseEmitter`。每次轮询调用 `ProjectAccess.canRead(userId, projectId)` 重新读取用户、普通成员和项目；失败只公开 `revoked / access_revoked`，不公开 SQL 或用户敏感字段。
- **后台显式传用户，不伪造登录主体。** 正确做法是把请求中的 `AuthenticatedUser.id()` 传给 `canRead`。错误做法是在调度线程直接调用 `requireRead`，或把 `SecurityContext` 长期附着到守护线程；前者会误判匿名，后者会让权限与线程清理难以界定。
- **配额先于异步资源。** 全局和每用户计数在同一配额监视器内用原子计数变更，连接通过 `AtomicBoolean` 只归还一次。正确顺序是鉴权与资源校验、配额、`SseEmitter`；若先创建 emitter 后报 429，就已经无法按约定返回纯 JSON 建流错误。
- **有界调度与统一清理。** 固定四线程的守护调度器处理所有连接。首帧同步补读，已终态资源补完后立即完成；其他连接按轮询周期读取。completion、timeout、error、撤权、终态、限时重连和 `@PreDestroy` 都取消对应 future、移除引用并归还槽位。`shutdownNow()` 后有界等待，避免测试或应用退出遗留周期任务。
- **主动到期而不是 Servlet 异常。** 到达 `max-duration-seconds` 先发 `reconnect` 和最新有效游标，再正常 `complete()`，让浏览器用 `Last-Event-ID` 续读。空闲心跳不设置 `id`，不能推进续读位置。
- **异步分派不等于放开原请求或新建一次订阅。** `SecurityConfig` 仅对 `DispatcherType.ASYNC` 放行完成/超时/错误后的重新分派；`DispatcherType.REQUEST` 仍走原来的认证、管理员与项目路径规则。Controller 收到 ASYNC 时结束该轮处理，不再建流或重新占槽，避免空 `@AuthenticationPrincipal` 的 NPE 和第二轮订阅。不要改成 `/api/**.permitAll()`，也不要给 SSE 地址配置匿名访问。
- **作业双游标必须成对防漏读。** 事件和日志有不同序号空间，`id` 使用 `e:<eventSeq>,l:<logSeq>`。事件帧不能预先带上本批尚未发出的日志游标，否则断线重连会跳过未取得的日志。编码与发布使用各自单数字游标。

## 考虑过的备选方案

- **进程内 `ConcurrentHashMap` 订阅加事件回调。** 同实例延迟可能更低，但实例 B 写入数据库后，实例 A 的订阅得不到通知；实例重启还会丢失尚未落库的实时分发。因此没有把内存分发作为权威来源。
- **引入 WebFlux 或消息中间件。** 可增加响应式栈、部署与一致性问题；本轮已有 Spring MVC 和共享 MySQL 足以实现游标滚动读取，没有增加依赖。
- **只在新建 HTTP 请求时校验 JWT。** 无法关闭已经建立的连接；实时 `userId` 回查询让撤销审核或移出项目在下一个周期生效。
- **单游标或无上限轮询。** 单游标会混淆作业事件与日志；无界拉取会放大单个资源的积压，影响所有用户。两者都不采用。

## 后果

跨实例不需要共享 Java 内存对象，重启后可以从数据库续读，判权与业务结果有同一事实源。代价是数据库按活跃连接周期查询，撤权最坏延迟为一个轮询周期；公共云阈值不应简单把一个实例的 128 理解成全站总额。

如果事件生产速度持续高于每周期 64 条，界面会暂时落后，但不会因采用无限批次而占满内存。`uncertain` 在现有业务中可能允许后续真实回执修正，流按既定终态规则先关闭；需要继续观察不确定资源的客户端应以最后游标重新订阅。

Nginx 必须关闭响应缓冲，并把工作时间配置到大于主动重连期限。MockMvc 能证明异步分派与输出字节，却不能证明公网 TLS、慢客户端背压、TCP half-open 或真实多实例网络的边界；这些需要部署验收，不能在本地测试结论里宣称。

## 验证

在 `server/` 使用 JDK 21 运行指定回归；PowerShell 需给 `-Dtest` 的逗号列表加引号：

```powershell
.\mvnw.cmd -B -ntp "-Dtest=ProjectEventStreamTests,ProjectRunServiceTests,CodingServiceTests,ReleaseServiceTests,ProjectPermissionMatrixTests" test
```

`ProjectEventStreamTests` 用真实 `SecurityFilterChain`、MockMvc 与 H2 数据面覆盖首帧补读、增量、续读、终态异步完成、撤权、非法游标、429 和主动到期。正常 `SseEmitter` 的内部完成结果是 `DeferredResult.RESULT_NONE`，正确做法是用有界 `MvcResult.getAsyncResult(long)` 等真实 dispatch latch，不要期待普通 asyncResult 一定等于 emitter，也不要用无界等待或 `Thread.sleep`。原始 Servlet timeout 由真实 listener 触发后走错误分派，验证不返回 401/403 且归还槽，不把这条路径称为正常 SSE 完成。

另运行 `node scripts/check-openapi.mjs`、决策笔记与文档链接校验，以及 `git diff --check`。真实 Nginx 与多实例协同不在这些命令的证明范围。

## 适用范围

- `server/src/main/java/cloide/server/common/sse/ProjectEventStreamManager.java`
- `server/src/main/java/cloide/server/common/sse/SseCursor.java`
- `server/src/main/java/cloide/server/security/SecurityConfig.java`
- `server/src/main/java/cloide/server/module/project/service/ProjectAccess.java`
- `server/src/main/java/cloide/server/module/job/`
- `server/src/main/java/cloide/server/module/coding/`
- `server/src/main/java/cloide/server/module/release/`
- `server/src/test/java/cloide/server/module/stream/ProjectEventStreamTests.java`
- `docs/openapi/openapi-job.json`
- `docs/openapi/openapi-coding.json`
- `docs/openapi/openapi-release.json`
- `docs/protocol/browser-sse-event-stream.md`
