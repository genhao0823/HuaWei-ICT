# 后端审计缺陷记录（第二轮：AI 与 WebSocket）

- 审计日期：2026-12-16
- 基线：分支 `fix/audit-r2-ai-websocket-hardening` 的当前工作区。下文以文件与方法定位，不以旧提交行号作为长期事实。
- 范围：第一轮报告附录 C 未深度覆盖的 `server/src/main/java/cloide/server/websocket/` Monitor 路径与 `server/src/main/java/cloide/server/module/ai/`。第一轮已经另行审计的 Agent 认证和业务帧异常边界不重复计数。
- 方法：逐条阅读源码、既有实现注释和相邻测试，确认异常、并发、事务与协议分支可到达；以 JUnit 5、Mockito、受控回环 HTTP 或包内测试构造器做回归。未启动真实 Redis、RabbitMQ、SMTP、钉钉、Webhook 或公网模型服务。
- 结论：确认并处理 11 条，其中高 3 条、中 8 条。安全策略变化集中在 AI 出站重定向与特殊用途地址段、问答非降级错误边界、Monitor ticket 容量和订阅一致性。

本文是本轮十一项缺陷的事实源。实施安排见[开发计划](../plans/20261216-第二轮审计AI与WebSocket加固.md)，实际验证与文件清单见[开发日志](../logs/20261216-第二轮审计AI与WebSocket加固.md)。第一轮范围的交叉链接见[第一轮报告附录 C](20261123-后端审计缺陷记录-第一轮.md#附录-c-审计未覆盖的范围)。

## 先看这里

状态沿用第一轮报告：待修复、修复中、已修复待验证、已验证、暂缓。只有对应代码与回归命令实际执行成功后，条目才进入“已验证”。测试替身证明的是 Java 分支和可观察副作用，不冒充真实中间件或真实模型端到端验收。

本轮没有新增 REST 端点，没有改变 Monitor WebSocket 帧结构。`POST /api/ws/monitor-ticket` 仍返回原成功载荷；仅在 OpenAPI 中补齐新出现的容量 42909 和 Redis 故障 50302 响应。没有修改数据库迁移、`pom.xml` 或依赖版本。

## 总览表

| 编号 | 严重度 | 问题 | 核实方式 | 状态 |
|---|---|---|---|---|
| R2-WS-01 | 中 | Redis ticket 的 `DataAccessException` 冒泡为 500 | 源码实证 + Mockito 回归 | 已验证 |
| R2-WS-02 | 高 | 单 JVM 待消费 ticket 无硬容量上限 | 源码实证 + 小容量/并发回归 | 已验证 |
| R2-WS-03 | 中 | 畸形终端字段断连，单会话关闭失败中止撤权扫描 | 源码实证 + Handler 回归 | 已验证 |
| R2-WS-04 | 高 | 订阅注册表 Map-of-Maps 竞态丢失或残留订阅 | 源码实证 + 并发回归 | 已验证 |
| R2-AI-01 | 高 | AI 出站自动跟随 302，特殊用途地址段漏拦 | 源码实证 + 地址/回环 302 回归 | 已验证 |
| R2-AI-02 | 中 | Spring AI 转换异常、空值和字节上限处理不一致 | 源码实证 + Provider 回归 | 已验证 |
| R2-AI-03 | 中 | 四个工具漏传 `serverId` 时触发 NPE | 源码实证 + 工具返回值回归 | 已验证 |
| R2-AI-04 | 中 | 未预期运行时异常使诊断/问答审计永久 running | 源码实证 + 审计状态机回归 | 已验证 |
| R2-AI-05 | 中 | 问答降级掩盖 SSRF 拦截与 AI 禁用错误 | 源码实证 + 错误传播回归 | 已验证 |
| R2-AI-06 | 中 | 通知渠道异常串扰，邮件地址未清洗 | 源码实证 + 多渠道 Mock 回归 | 已验证 |
| R2-AI-07 | 中 | 重复告警解释误入 DLQ，健康报告 ID 未回填 | 源码实证 + 重复键/ID 回归 | 已验证 |

## 逐条记录

下文路径省略公共前缀：Java 源码在 `server/src/main/java/cloide/server/` 下，测试在 `server/src/test/java/cloide/server/` 下。

### R2-WS-01 Redis ticket 的 `DataAccessException` 冒泡为 500

- 状态：已验证 ｜ 严重度：中
- 位置：`websocket/RedisMonitorTicketServiceImpl.java` 的 `issue()`、`consume()`。
- 现象与影响：Redis 不可达时，签发接口和握手拦截器收到未经分类的数据访问异常。前者落到通用 500，后者无法按既有 Javadoc 约定得到 401 拒绝；故障语义与业务接口不一致。
- 根因：两个 Redis 调用都没有捕获 Spring 的 `DataAccessException`。Javadoc 已声明 Redis 故障 fail-fast、消费按未认证处理，但代码没有实现承诺。
- 修复：签发捕获数据访问异常，记录不含 ticket、用户快照和凭据的 WARN，仅输出异常类名，再抛 `BusinessException(ErrorCode.REDIS_UNAVAILABLE)`，即 HTTP 503、业务码 50302；消费同样只记录异常类名并映射 `UNAUTHORIZED`，保持握手拒绝语义。原 JSON 序列化/反序列化处理不改。
- 回归用例：`websocket/RedisMonitorTicketServiceTests` 分别让 `SET` 和 `GETDEL` 抛 `DataAccessException`，断言签发得到 `REDIS_UNAVAILABLE`、消费得到 `UNAUTHORIZED`，同时保留既有成功、损坏 JSON 和空票据用例。

### R2-WS-02 单 JVM 待消费 ticket 无硬容量上限

- 状态：已验证 ｜ 严重度：高
- 位置：`websocket/MonitorTicketServiceImpl.java` 的 `issue()`、`purgeExpiredTickets()`。
- 现象与影响：已登录用户可以连续申请 ticket，在每分钟定时清理前持续扩大 `ConcurrentHashMap`。大量未消费票据可造成堆内存压力和清理耗时上升。
- 根因：定时清理只限制过期条目的存活时间，不限制任意时刻的条目数；签发写入前没有容量闸门。
- 修复：设置默认待消费上限 `4096`，保留原 TTL/Clock 测试入口并增加可注入小容量的包级构造器。签发先取得原子容量许可，饱和时立即清理过期条目并重试许可；仍为满容则拒绝，不创建可无限突破上限的并发写入。消费和过期清理在确实删除条目时释放许可。新增专属 `MONITOR_TICKET_LIMIT_REACHED`，HTTP 429、业务码 42909；没有借用 AI、SSH 或 Agent 的限流码，也没有用 Redis 50302 误报内存实现故障。
- 回归用例：`websocket/MonitorTicketServiceTests` 用小容量实例覆盖“满容但存在过期 ticket，即时清理后允许签发”和“全部是未过期 ticket，返回 42909”；保留一次性消费、到期边界、定时清理和并发单消费测试。
- 关联：`ErrorCode.java`、`MonitorTicketController.java` 和 `openapi-server.json` 只补充错误响应说明。

### R2-WS-03 畸形终端字段断连，单会话关闭失败中止撤权扫描

- 状态：已验证 ｜ 严重度：中
- 位置：`websocket/MonitorWebSocketHandler.java` 的 `handleTextMessage()`、`recheckIdleSessions()`。
- 现象与影响：`terminal.*` 的 `cols` 等字段类型错误会让 `treeToValue` 抛 `JsonProcessingException` 逃逸到 WebSocket 容器，整条长连接被拆除。定时撤权扫描中，一条僵尸连接关闭失败又会阻断后续连接的清理，使已撤权会话继续存活。
- 根因：终端分支只捕获 `BusinessException`；扫描循环没有逐会话的故障隔离。
- 修复：`JsonProcessingException` 与业务异常一样回送 `INVALID_REQUEST_PARAMETER`（40002），不主动关闭连接。扫描不再向调度器声明整体 `IOException`，循环逐项捕获 `IOException | RuntimeException`，WARN 只带 `sessionId` 和异常类，然后继续关闭其余撤权会话。
- 回归用例：`websocket/MonitorWebSocketHandlerTests` 增加畸形终端载荷回送 40002、原连接未关闭；首个撤权连接 `close()` 抛 `IOException` 时，第二个撤权连接仍收到策略违规关闭。

### R2-WS-04 订阅注册表 Map-of-Maps 竞态丢失或残留订阅

- 状态：已验证 ｜ 严重度：高
- 位置：`websocket/MonitorSubscriptionRegistry.java` 的 `subscribe()`、`unsubscribe()`。
- 现象与影响：并发订阅与退订时，新订阅可能写入已经被条件删除的孤儿内部 Map；不同步更新会话的 `subscribedServerIds` 与服务器索引，还可能留下已退订的陈旧发布目标。结果是监控更新静默丢失或发给不再订阅的连接。
- 根因：`computeIfAbsent(...).put(...)` 与“读内部 Map → 删条目 → 判断空 → 条件删除键”不是一个原子操作；会话订阅 Set 与服务器索引也分属两阶段更新。
- 修复：对同一 `serverId` 使用 `byServer.compute` 串行化内部 Map 和会话 Set 的对应更新。订阅惰性创建并放入，重复订阅仍幂等；退订确实移除会话订阅后删除索引，空内部 Map 通过返回 `null` 原子删除。`remove()` 继续复用退订入口。
- 回归用例：`websocket/MonitorSubscriptionRegistryTests` 保留常规订阅、重复订阅、退订与连接清理，新增显式控制启动、同步点、释放和有界终止的并发交替操作，断言存活订阅不丢，且最终 Set 与服务器索引一致。测试不用真实 sleep。

### R2-AI-01 AI 出站自动跟随 302，特殊用途地址段漏拦

- 状态：已验证 ｜ 严重度：高
- 位置：`module/ai/provider/AiEgressPolicy.java`、`OpenAiCompatibleProvider.java`、`SpringAiChatClient.java`；新增同包 `NoRedirectClientHttpRequestFactory.java`。
- 现象与影响：公网 endpoint 先通过地址策略，再返回指向云 metadata 或内网地址的 302，底层 `HttpURLConnection` 可自动访问重定向目标，服务端没有机会再次执行 `AiEgressPolicy`。地址判定还遗漏 CGNAT、基准测试、未指定地址和 NAT64 空间。
- 根因：两个 Provider 使用默认 `SimpleClientHttpRequestFactory`，没有关闭 `instanceFollowRedirects`；特殊地址判断主要依赖 JDK 分类方法和少量精确地址，未覆盖所有请求的保留段。
- 修复：新增无重定向请求工厂，覆写 `prepareConnection` 强制 `setInstanceFollowRedirects(false)`，两个 Provider 共用，同时保留原连接/读取超时及 OpenAI 测试构造器 `preserveBuilderFactory` 的 Mock 注入路径。地址策略按字节前缀拦截 `0.0.0.0/8`、`100.64.0.0/10`、`198.18.0.0/15`、`64:ff9b::/96`，并兼容 JDK 对 IPv4 映射地址的归一化。
- 边界：本次选择禁止自动跟随，而不是在重定向后重新解析并放行。这样北向模型响应若返回 3xx，会进入既有 HTTP/Provider 异常分类；DNS 校验与实际连接之间的既有 TOCTOU 已知限制不因本项消失。
- 回归用例：`AiEgressPolicyTests` 覆盖四个新增网段及相邻边界；工厂测试验证实例重定向标志被显式关闭，受控回环 HTTP 的 302 不被自动跟随，`OpenAiCompatibleProviderTests` 继续覆盖原 Builder 工厂保留语义。

### R2-AI-02 Spring AI 转换异常、空值和字节上限处理不一致

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/provider/SpringAiChatClient.java` 的 `ask()`。
- 现象与影响：上游非法结构可逃逸为 500；结果的首项、`output` 或 `metadata` 为 null 时可触发 NPE；回答只按字符上限判断，未执行统一的 UTF-8 字节预算。
- 根因：工具化问答 Provider 没有完整复用 `OpenAiCompatibleProvider.chat()` 已有的异常分类、结构防御和响应大小检查。
- 修复：捕获 `HttpMessageConversionException | RestClientException` 并转为 `AI_RESPONSE_INVALID`，网络超时/不可用和 429 的既有专属分类保持在前；对响应结果、output 和 metadata 判空，这些结构缺失、空或空白内容以及 `content.getBytes(UTF_8).length > maxResponseBytes` 均拒绝为 50305。metadata 存在但其 usage 字段缺失时使用零值对象，不再解引用 null。
- 回归用例：新增 `SpringAiChatClientTests`，覆盖响应转换异常、空 output、空 metadata、超出字节上限以及正常回答/usage。

### R2-AI-03 四个工具漏传 `serverId` 时触发 NPE

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/tools/AiReadOnlyTools.java` 的 `getServerStatus()`、`getLatestMetrics()`、`getMetricsHistory()`、`proposeCommandRun()`。
- 现象与影响：模型漏传 `serverId` 时，`Map.of` 因 null 值抛 NPE，中断本次工具调用链，而不是返回可供模型纠正的结构化参数错误。
- 根因：四个入口在 `execute()` 的 `requireServerId` 校验前就构造含 null 的参数 Map；已有 `listAlertRecords` 则使用空安全值。
- 修复：四个入口统一将 null 暂时转换为 `""` 并交给既有 `requireServerId`，不绕过校验、不查询业务服务，稳定返回 `{"error":"invalid_request_parameter"}`。
- 回归用例：`AiReadOnlyToolsTests` 对四个工具分别传 null，断言返回结构化错误 JSON 且无 NPE；保留正常工具调用和命令提案白名单测试。

### R2-AI-04 未预期运行时异常使诊断/问答审计永久 running

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/service/AiDiagnosisService.java` 的 `diagnose()`；`AiQaService.java` 的 `ask()`、`askNoTools()`、`failAudit()`。
- 现象与影响：Provider、序列化以外的运行时异常在建立审计行后直接逃逸，`ai_diagnostic_runs` 或 `ai_qa_runs` 永远停留在 running。问答原 `failAudit()` 没有任何调用方，错误历史无法收口。
- 根因：诊断只处理业务异常和 `JsonProcessingException`；问答只有正常完成写入，未将失败收尾放到已建立审计行后的所有退出路径。
- 修复：诊断捕获非预期 `RuntimeException`，有审计行时以 `INTERNAL_SERVER_ERROR` 尝试 `failAudit`，再传播原异常；问答对非降级业务异常和其他运行时异常做同样处理。无工具路径对可降级业务异常、序列化异常和其他非业务运行时异常返回 null；安全检查或策略业务异常先按白名单判断并继续上抛。若 `failRun` 自身失败，WARN 记录异常类并把审计异常作为 suppressed 附着到原异常，不能用审计失败替换原始故障。
- 回归用例：`AiDiagnosisServiceTests`、`AiQaServiceTests` 让 Provider 抛未预期运行时异常、策略拒绝业务异常，断言 `failRun` 被调用且状态/错误码正确、原异常类型保持；既有正常完成和允许降级的测试继续断言 `completeRun`。

### R2-AI-05 问答降级掩盖 SSRF 拦截与 AI 禁用错误

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/service/AiQaService.java` 的 `askWithFallbackChain()`、`askNoTools()`。
- 现象与影响：`AI_PROVIDER_ENDPOINT_BLOCKED`（50306）和 `AI_DISABLED_OR_REDACTION_FAILED`（50304）被转化为 HTTP 200 降级内容。调用方看不到出口策略拒绝或 AI 已禁用，排查与告警被静默掩盖。
- 根因：工具版和无工具版对所有 `BusinessException` 一律进入下一降级阶段，没有区分暂时性 Provider 故障与必须显式反馈的策略结果。
- 修复：建立明确白名单，仅 `AI_PROVIDER_UNAVAILABLE`、`AI_PROVIDER_TIMEOUT`、`AI_RESPONSE_INVALID`、`AI_RATE_LIMIT_REACHED` 可降级；50306、50304 及其他业务异常立即向上抛，由 `ask()` 写入失败审计并保持真实错误码。
- 回归用例：`AiQaServiceTests` 分别从工具路径、无工具路径抛 50306，断言调用方收到同一业务码、`failRun` 被调用且没有确定性 HTTP 200 结果；补充 50304 和不可降级业务异常，原有四类暂时错误仍可降级。
- 关联：OpenAPI 的问答说明须与这一白名单一致，不扩大工具权限或执行能力。

### R2-AI-06 通知渠道异常串扰，邮件地址未清洗

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/notify/AiHealthReportNotifier.java`、`AiAlertExplanationNotifier.java` 的分发和邮件组装。
- 现象与影响：邮件发送抛异常会跳过同一次通知中的钉钉和 Webhook；`split(",")` 产生首尾空格或空字符串地址。单渠道故障放大成全部渠道未送达。
- 根因：三个发送调用共用一个外层 try；收件人直接使用原文拆分。
- 修复：邮件、钉钉、Webhook 各自独立 `try/catch (Exception)`，失败仅记 WARN，含渠道、报告日或记录 ID 和异常类，不记录 URL、密钥参数或正文。各自的收件人解析辅助方法按逗号拆分、逐项 trim、过滤空白；没有有效收件人时跳过邮件发送。
- 回归用例：两个通知器测试分别令邮件发送抛异常，断言钉钉和 Webhook 仍被调用；带空格和连续逗号的收件人列表得到清洗后的地址，纯空白列表不调用邮件发送器。所有外部客户端均为 Mock。

### R2-AI-07 重复告警解释误入 DLQ，健康报告 ID 未回填

- 状态：已验证 ｜ 严重度：中
- 位置：`module/ai/consume/AiAlertExplanationConsumer.java` 的业务事务与提交通知；`module/ai/service/AiHealthReportService.java` 的 `persist()`。
- 现象与影响：同一 `alert_record_id` 并发投递时，两个消费者都可能在 `existsConsumed` 后调用模型，第二个解释 insert 撞唯一键并抛 `DuplicateKeyException`，随后被容器重试并可能进入 DLQ；重复成功路径还可能发出重复通知。另一方面，健康报告 upsert 后 VO 的 ID 一直是 null，手工生成响应和 Webhook 的 `report_id` 都缺失。
- 根因：Redis 式“先查后写”不能替代数据库唯一约束的冲突分类；解释保存与消费记录缺少针对已知重复键的幂等收敛。健康报告只依赖 upsert 影响行数，没有回读唯一自然日对应的数据库 ID。
- 修复：消费者让首个解释事务在重复键逃逸后完整回滚，再开启独立事务 upsert/翻转本事件的 consumed 记录并按成功返回，不在已回滚事务里继续写，也不发送补充通知；只有首次解释事务正常提交才调度通知。其他数据库异常仍按原语义向上传播以供重试。健康报告在成功 upsert 后按 `reportDate` 回读，非 null 且 ID 非 null 时回填 VO，Mock 未配置回读时安全跳过。由于 `result_json` 在主键回读前序列化，列表和详情读取还会以数据库主键列覆盖 JSON 中的空 ID，避免回看时再次丢失。
- #### 事务理由
  重复键异常必须越过 `TransactionTemplate` 回调边界才能触发回滚，因此不在回调内部简单吞掉。补偿事务只写消费幂等记录，不重新保存解释，也不依赖 PostgreSQL 在错误事务内继续可读写的假设；本项目 MySQL 同样获得一致语义。
- 回归用例：`AiAlertExplanationConsumerTests` 令 `save` 抛 `DuplicateKeyException`，断言异常不再向外传播、消费记录独立写入或翻转、通知永不发送；普通保存失败仍抛且不消费，首次成功只通知一次。`AiHealthReportServiceTests` 覆盖 `generate()` 返回值 ID 回填并原样传给通知器；`AiHealthReportResultJsonTests` 覆盖旧 `result_json` 缺 ID 时以实体主键补齐。
- 边界：单元测试验证调用顺序和副作用，不声称在真实 RabbitMQ/MySQL 并发条件下完成端到端验证；唯一键仍是最终防线。

## 共性开发约束

1. 新增出站 HTTP 客户端必须明确禁止自动重定向，并利用统一地址策略；不得只依赖“初次 URL 是公网”这一条件。
2. 新业务异常进入问答降级前必须加入明确白名单，默认不降级；策略拒绝、脱敏失败和 SSRF 拦截必须可见并在审计中收敛。
3. Monitor 会话级操作优先按 `serverId` 原子更新关联状态；异步循环和批处理必须逐项隔离故障，不能让一条坏记录掩盖其余清理动作。
4. 日志不得记录 ticket 原文、API Key、通知 URL 秘密参数或模型正文；并发测试必须有可控事件顺序、有界等待和资源清理。
5. 重复键是并发幂等的正常可能结果，但仅对已知唯一冲突做成功收敛，不得把所有 `DataAccessException` 吞成 ACK。

## 验证记录

聚焦测试、`test-compile`、全量 `server/` 测试和仓库脚本的真实执行命令与结果统一记录在[开发日志](../logs/20261216-第二轮审计AI与WebSocket加固.md)。真实 Redis/RabbitMQ/MySQL/SMTP/外部通知及企业模型服务端到端验证不在本轮执行范围内，不能把 Mock 或编译成功写成这些环境“已经通过”。

长期安全与事务取舍见[AI 出站与 Monitor 审计加固决策笔记](../../.agents/notes/implemented/bug-fix/2026-12-16-ai-ssrf-and-ws-audit-hardening.md)。
