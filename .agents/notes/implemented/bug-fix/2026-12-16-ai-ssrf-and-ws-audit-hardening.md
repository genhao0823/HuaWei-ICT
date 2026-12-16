# Agent 笔记：AI 出站与 Monitor 长连接的失败边界

状态：已实现

## 先说结论

AI Provider 只访问通过策略校验的原始端点，不自动跟随 HTTP 重定向；SSRF（服务端请求伪造，指攻击者借服务端访问内网或云元数据）不会因 302 绕过首跳地址检查。运维问答只允许四类暂时性 Provider 故障降级，策略拒绝和配置失败必须返回真实错误并关闭 running 审计行。Monitor 票据、订阅和会话清理必须同时考虑容量与并发，开发者不能只靠周期任务、先查后写或外层统一 catch 处理这些边界。

## 问题

第一轮审计没有深入 Monitor WebSocket 与 AI 模块。第二轮发现两类容易误判为“已经有防线”的问题。

第一类是首跳检查被后续行为绕过。`AiEgressPolicy` 只检查配置的端点，底层 `HttpURLConnection` 却默认跟随重定向；CGNAT（运营商级 NAT，RFC 6598 的 `100.64.0.0/10`）等特殊地址也不在原有分类里。另一个类似情况是问答把所有业务异常一律降级：虽然 SSRF 已被拦截，调用方却只看到 HTTP 200，无法识别 50306；未预期异常又会让已创建的审计行一直 running。

第二类是单线程看起来正确、并发或失败时失去约束。ticket 只有定时清理没有数量上限，订阅的会话 Set 与服务器 Map 分两步修改，撤权扫描中的一条坏连接会阻断后续连接，邮件故障会阻断后续通知渠道。告警解释的“先查幂等记录再插入”也不能代替数据库唯一键。

## 决策

### 1. AI 出站只认受检原始端点，不自动跟跳

`OpenAiCompatibleProvider` 和 `SpringAiChatClient` 使用同包 `NoRedirectClientHttpRequestFactory`，在每次准备 `HttpURLConnection` 时显式关闭实例级重定向。新增 AI 出站实现必须复用该工厂，不允许重新实例化默认 `SimpleClientHttpRequestFactory` 后直接使用。`OpenAiCompatibleProvider` 的测试构造器在 `preserveBuilderFactory=true` 时仍保留 Mock 工厂，这一条只用于测试，不是绕过生产安全策略的公共配置。

- 正确做法：Provider 收到 3xx 后按现有异常分类处理，并记录不含 URL 秘密参数的日志。
- 错误做法：先验证 `https://provider.example`，再自动访问它返回的 `https://169.254.169.254/`。
- 网段判定：`AiEgressPolicy` 除既有环回、私网、链路本地与云元数据外，必须继续拒绝 `0.0.0.0/8`、`100.64.0.0/10`、`198.18.0.0/15`、`64:ff9b::/96`。新增特殊地址段应按地址字节和掩码判断，不能只依赖 JDK 的私网分类方法。
- 已知边界：本项没有实现“逐跳重新校验后允许重定向”，也没有消除 DNS 校验与真实连接之间的既有 TOCTOU（检查时间与使用时间之间的竞争）窗口。需要合法 3xx 的企业 Provider 应另行设计逐跳校验，而不是重开全局自动跟随。

### 2. 问答采用降级白名单，所有已建审计行必须有终态

只有 `AI_PROVIDER_UNAVAILABLE`、`AI_PROVIDER_TIMEOUT`、`AI_RESPONSE_INVALID`、`AI_RATE_LIMIT_REACHED` 可以进入无工具调用或确定性监控摘要。`AI_PROVIDER_ENDPOINT_BLOCKED`、`AI_DISABLED_OR_REDACTION_FAILED` 以及新出现的业务异常默认向上抛，由 `ask()` 写 `failRun`；诊断和问答的未预期运行时异常也必须先尝试写失败审计。

`failRun` 自身失败时，保留最初业务异常，将审计异常作为 suppressed（被压制的附加异常）并记录异常类；不能用第二个数据库异常替换原始故障，更不能因此把调用当成降级成功。无工具路径也不能用一个宽泛 `catch (RuntimeException)` 把策略异常吞成正常回答。

- 正确做法：新增一种 Provider 业务错误时，先决定是否属于上述四项；不是白名单就显式失败。
- 错误做法：为了维持“问答总能回答”，对 `BusinessException` 或 `RuntimeException` 一概返回 HTTP 200。

### 3. Monitor 的容量、索引和故障隔离必须按失败场景实现

内存 ticket 默认最多 4096 条待消费记录。签发先取得原子容量许可，满容时即时清理过期项再重试；仍满则返回专属 42909。消费和清理只在确实删除条目时释放许可，不能只比较 `ConcurrentHashMap.size()` 后直接 `put()`，否则多个线程会同时越过上限。4096 是当前防御默认值，不是租户配额；需要独立配置或大集群共享容量时，应使用 Redis 实现并另立方案。

订阅与退订对同一 `serverId` 的会话 Set 和服务器索引在同一个 `byServer.compute` 回调中更新，内部 Map 为空时原子删除键。定时撤权扫描逐会话捕获关闭异常，单条失败只记录 session ID 与异常类，后续会话仍然清理。终端字段树转换错误回 40002，不撕毁整个 Monitor 连接。

### 4. 通知渠道彼此隔离，重复键先回滚再做幂等补偿

健康报告和告警解释的邮件、钉钉、Webhook 分别捕获异常，单渠道失败不能阻断其余渠道；日志不输出目标 URL 或正文。收件人按逗号拆分、trim 并过滤空白，空列表不发信。

告警解释保存遇到已知 `DuplicateKeyException` 时，让原事务回滚，再在独立事务中 upsert/翻转 consumed 记录并成功确认。重复投递不重新保存解释、不发送补充通知；其他数据库异常继续触发原有有限重试与失败留痕。不能在事务回调内部简单吞掉重复键，否则事务是否回滚和数据库错误后继续写的语义不清楚。

健康报告 upsert 成功后必须按唯一 `reportDate` 回读数据库实体并在可用时回填 VO ID；生成响应和异步 Webhook 因而使用同一个真实 `report_id`，而 Mock 未配置回读时允许 null 安全跳过。

## 考虑过的备选方案

- **拦截首跳，但允许重定向链并逐跳复核**：功能更兼容，却需要可靠的 URI 解析、相对 Location、凭据跨域清除、跳转次数和每跳 DNS 校验。当前 AI Chat Completions 不依赖 3xx，本轮选择默认拒绝，避免用不完整实现扩大 SSRF 面。
- **沿用任意既有 429 作为 ticket 满容错误**：可少加枚举，但现有码分别表示 AI、SSH、Agent 等专属限制，会误导客户端和监控，因此新增独立 42909，不改其它业务码。
- **继续用 ComputeIfAbsent 加条件 remove，并依赖压力测试**：不能提供 Set/Map 同一操作序列的保证；以 compute 覆盖两边状态更新才可按 serverId 线性化。
- **所有 AI 或通知故障都静默降级**：可用性表面上更好，但会隐藏策略拒绝、审计停滞和全渠道失败。只对明确暂时性错误降级，并对渠道逐项记录失败。
- **重复键在原事务里直接当作成功**：可能留下 rollback-only 事务或数据库错误后的写入问题，而通知条件也容易重复。选择原事务回滚、独立幂等补偿，明确只通知首次成功者。

## 后果

- 收益：AI 首跳 SSRF 防线不再被自动 302 绕过；策略错误对客户端和审计可见；Monitor 的内存上限、订阅一致性和撤权清理不再依赖理想时序；重复解释不制造额外 DLQ 或重复通知。
- 代价：合法使用 3xx 的模型端点会失去兼容性，需要以后专门实现逐跳校验。ticket 原子计数必须与每条删除、插入路径同步维护；新增存储操作时必须补充计数与并发测试。重复键补偿多一次短事务，成功确认依赖消费记录补偿事务也提交成功。
- 边界：Mockito、H2 或回环 HTTP 不证明真实 Redis、Broker、SMTP、外部通知和企业 Provider 已完成端到端验收。WebSocket 的原子 compute 只覆盖单 JVM 内的索引，不替代跨实例注册表。
- 文档：`openapi-server.json` 增加 ticket 42909/50302 响应，`openapi-ai.json` 澄清问答降级白名单；端点、成功载荷和工具权限不变。

## 验证

在 `server/` 使用环境变量指向的 JDK 21，并为 Maven 测试附加 `-DargLine="-Djdk.attach.allowAttachSelf=true"`：

```powershell
.\mvnw.cmd -B -ntp test '-Dtest=RedisMonitorTicketServiceTests,MonitorTicketServiceTests,MonitorWebSocketHandlerTests,MonitorSubscriptionRegistryTests,AiEgressPolicyTests,NoRedirectClientHttpRequestFactoryTests,OpenAiCompatibleProviderTests,SpringAiChatClientTests,AiReadOnlyToolsTests,AiDiagnosisServiceTests,AiQaServiceTests,AiHealthReportNotifierTests,AiAlertExplanationNotifierTests,AiAlertExplanationConsumerTests,AiHealthReportServiceTests,AiHealthReportResultJsonTests' '-DargLine=-Djdk.attach.allowAttachSelf=true'
.\mvnw.cmd -B -ntp test '-DargLine=-Djdk.attach.allowAttachSelf=true'
```

覆盖四类特殊地址段、302 不跟随、Spring AI 结构/字节校验、问答非降级错误及失败审计、ticket 容量与并发消费、订阅并发一致性、逐会话清理、通知渠道隔离、重复键幂等与真实报告 ID 回填。仓库级复核：

```powershell
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
node scripts/check-openapi.mjs
git diff --check
```

## 适用范围

- `server/src/main/java/cloide/server/module/ai/provider/`
- `server/src/main/java/cloide/server/module/ai/service/`
- `server/src/main/java/cloide/server/module/ai/tools/`
- `server/src/main/java/cloide/server/module/ai/notify/`
- `server/src/main/java/cloide/server/module/ai/consume/`
- `server/src/main/java/cloide/server/websocket/`
- `server/src/main/java/cloide/server/common/ErrorCode.java`
- `server/src/main/java/cloide/server/module/metrics/controller/MonitorTicketController.java`
- `server/src/test/java/cloide/server/module/ai/`
- `server/src/test/java/cloide/server/websocket/`
- `docs/openapi/openapi-ai.json`
- `docs/openapi/openapi-server.json`
- [第二轮缺陷记录](../../../../docs/bug-fix/20261216-后端审计缺陷记录-第二轮-AI与WebSocket.md)
- [开发计划](../../../../docs/plans/20261216-第二轮审计AI与WebSocket加固.md)
- [开发日志](../../../../docs/logs/20261216-第二轮审计AI与WebSocket加固.md)
