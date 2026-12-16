# 开发日志: 第二轮审计 AI 与 WebSocket 加固

**日期**: 2026-12-16
**操作人**: AI 编程代理（根代理统筹，四个独立分片并行实现）

## 改动内容

### 新增

- 新增第二轮十一项缺陷记录、开发计划、开发日志和长期失败边界决策笔记。
- WebSocket 新增 42909 专用错误码，以及 ticket 容量、长连接异常隔离和订阅并发一致性回归。
- AI 增加出站重定向禁用工厂、特殊地址段、Spring AI 结构校验、问答错误白名单与审计失败收尾、通知渠道隔离、重复解释幂等和健康报告 ID 回填回归。

### 修改

- R2-WS-01：Redis ticket 数据访问异常分别映射 50302 和 40100，日志只保留异常类名。
- R2-WS-02：内存 ticket 使用默认 4096 的硬容量与原子槽位计数，饱和先清过期项，仍满返回 42909；Controller/OpenAPI 补充 42909 和 50302 响应说明。
- R2-WS-03：终端字段转换错误返回 40002 不断连；撤权扫描逐会话隔离异常。
- R2-WS-04：订阅与退订按 `serverId` 在 `compute` 内同步修改会话 Set 和服务器索引。
- R2-AI-01：两种 Provider 不再自动跟随 302，地址策略补齐 `0.0.0.0/8`、`100.64.0.0/10`、`198.18.0.0/15`、`64:ff9b::/96`。
- R2-AI-02：Spring AI 对转换异常、output/metadata 空值和 UTF-8 响应字节超限返回 `AI_RESPONSE_INVALID`。
- R2-AI-03：四个只读工具允许 `serverId=null` 进入统一参数校验并返回结构化错误，不再 NPE。
- R2-AI-04/05：仅四类暂时性 Provider 故障允许问答降级，50304/50306 等显式失败；诊断和问答已建 running 审计行在非正常退出前尝试写 `failRun`，原异常优先保留。
- R2-AI-06：邮件、钉钉、Webhook 独立 catch；收件人拆分、trim、过滤空白，WARN 不含 URL/凭据/正文。
- R2-AI-07：重复解释唯一键冲突在原事务回滚后独立写消费幂等记录，不重复通知；健康报告 upsert 后回读 ID，并在 `result_json` 回看时以实体主键补齐。
- `openapi-ai.json` 澄清问答降级白名单和 50306/50304 的真实错误响应；第一轮附录 C 增加第二轮报告链接。

### 删除

- 无生产功能、REST 端点、数据库迁移或依赖被删除。

## 涉及文件

- `server/src/main/java/cloide/server/websocket/RedisMonitorTicketServiceImpl.java`
- `server/src/main/java/cloide/server/websocket/MonitorTicketServiceImpl.java`
- `server/src/main/java/cloide/server/websocket/MonitorWebSocketHandler.java`
- `server/src/main/java/cloide/server/websocket/MonitorSubscriptionRegistry.java`
- `server/src/main/java/cloide/server/module/ai/provider/AiEgressPolicy.java`
- `server/src/main/java/cloide/server/module/ai/provider/OpenAiCompatibleProvider.java`
- `server/src/main/java/cloide/server/module/ai/provider/SpringAiChatClient.java`
- `server/src/main/java/cloide/server/module/ai/provider/NoRedirectClientHttpRequestFactory.java`
- `server/src/main/java/cloide/server/module/ai/tools/AiReadOnlyTools.java`
- `server/src/main/java/cloide/server/module/ai/service/AiDiagnosisService.java`
- `server/src/main/java/cloide/server/module/ai/service/AiQaService.java`
- `server/src/main/java/cloide/server/module/ai/notify/AiHealthReportNotifier.java`
- `server/src/main/java/cloide/server/module/ai/notify/AiAlertExplanationNotifier.java`
- `server/src/main/java/cloide/server/module/ai/consume/AiAlertExplanationConsumer.java`
- `server/src/main/java/cloide/server/module/ai/service/AiHealthReportService.java`
- `server/src/main/java/cloide/server/common/ErrorCode.java`
- `server/src/main/java/cloide/server/module/metrics/controller/MonitorTicketController.java`
- `server/src/test/java/cloide/server/websocket/` 中上述四类对应测试
- `server/src/test/java/cloide/server/module/ai/provider/`
- `server/src/test/java/cloide/server/module/ai/tools/AiReadOnlyToolsTests.java`
- `server/src/test/java/cloide/server/module/ai/service/AiDiagnosisServiceTests.java`
- `server/src/test/java/cloide/server/module/ai/service/AiQaServiceTests.java`
- `server/src/test/java/cloide/server/module/ai/service/AiHealthReportServiceTests.java`
- `server/src/test/java/cloide/server/module/ai/service/AiHealthReportResultJsonTests.java`
- `server/src/test/java/cloide/server/module/ai/notify/AiHealthReportNotifierTests.java`
- `server/src/test/java/cloide/server/module/ai/notify/AiAlertExplanationNotifierTests.java`
- `server/src/test/java/cloide/server/module/ai/consume/AiAlertExplanationConsumerTests.java`
- `docs/openapi/openapi-ai.json`、`docs/openapi/openapi-server.json`
- `docs/bug-fix/20261216-后端审计缺陷记录-第二轮-AI与WebSocket.md`
- `docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md`
- `docs/plans/20261216-第二轮审计AI与WebSocket加固.md`
- `.agents/notes/implemented/bug-fix/2026-12-16-ai-ssrf-and-ws-audit-hardening.md`

## 验证记录

所有 Maven 命令均在 `server/` 使用环境变量 `JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot` 下的 JDK 21（实测 `21.0.12.1`），并附加 `-DargLine="-Djdk.attach.allowAttachSelf=true"`。

| 范围 | 命令摘要 | 分片实际结果 |
|---|---|---|
| WebSocket 四类 | `mvnw test -Dtest=RedisMonitorTicketServiceTests,MonitorTicketServiceTests,MonitorWebSocketHandlerTests,MonitorSubscriptionRegistryTests` | 29 项通过，0 失败/错误/跳过；主线程统一复跑待记录 |
| Monitor 邻近回归 | `mvnw test -Dtest=ProjectIsolationMonitorTests,MonitorBackpressureProtectionTests` | 4 项通过，0 失败/错误/跳过 |
| 工具/诊断/问答 | `mvnw test -Dtest=AiReadOnlyToolsTests,AiDiagnosisServiceTests,AiQaServiceTests` | 54 项通过，0 失败/错误/跳过；主线程统一复跑待记录 |
| 通知/消费/健康报告 | `mvnw test -Dtest=AiHealthReportNotifierTests,AiAlertExplanationNotifierTests,AiAlertExplanationConsumerTests,AiHealthReportServiceTests` | 32 项通过，0 失败/错误/跳过；主线程统一复跑待记录 |
| Provider 完整六类 | `mvn -B -ntp test -Dtest=AiEgressPolicyTests,OpenAiCompatibleProviderTests,SpringAiChatClientTests,NoRedirectClientHttpRequestFactoryTests,AiProviderBeanWiringTests,AiProviderResolverTests` | 55 项通过（11/23/12/2/1/6），0 失败/错误/跳过；主线程 185 项复跑再次覆盖 |
| 全部受影响测试 | 主线程合并上述测试类及 Monitor 邻近/Controller、`AiHealthReportResultJsonTests`，`mvn test` | 185 项通过，0 失败/错误/跳过，`BUILD SUCCESS`（2026-12-16 16:57:07 +08:00） |
| 全部测试源码编译 | `mvn -B -ntp "-DargLine=-Djdk.attach.allowAttachSelf=true" test-compile` | `BUILD SUCCESS`（2026-12-16 16:57:55 +08:00），490 个主源文件已在聚焦命令重编译，259 个测试源文件已重编译并第二次确认无待编译项 |
| 健康报告 JSON 补测 | `mvn test -Dtest=AiHealthReportResultJsonTests` | 1 项通过；断言 ID 与摘要确实来自 JSON 成功解析路径，不走损坏 JSON 回退 |
| `server/` 全量测试 | `mvn -B -ntp "-DargLine=-Djdk.attach.allowAttachSelf=true" test` | 1657 项通过，0 失败/错误/跳过，`BUILD SUCCESS`；耗时 2 分 14 秒，完成于 2026-12-16 17:00:17 +08:00 |
| Notes/Docs/OpenAPI/diff | 三个 Node 校验脚本与 `git diff --check` | 首轮 Notes 64 篇通过、Docs 401 篇链接通过、OpenAPI 20/20 通过、diff check 无输出；文档状态回写后做最终复核 |

运行中的分片没有把测试的成功范围扩大到真实 Redis、MySQL、RabbitMQ、SMTP、钉钉/Webhook 或企业模型端到端验收。

## 当前进度

十一项源码修复、164 项独立定向复测、1657 项全量服务端测试、64 篇决策笔记、401 篇文档链接与 20/20 OpenAPI 契约校验已全部通过，待 PR 的 GitHub Actions 流水线验收合入 `preview`。

## 备注

- 没有执行 `git commit`、`git push`，没有修改 `pom.xml`，没有触碰 `.workbuddy/`。该目录原本就是未跟踪状态，不属于本轮改动。
- 新增的容量错误码是 42909，未复用属于 AI/SSH/Agent 的错误码。
- 并发测试使用启动屏障和有界等待，不使用 `Thread.sleep` 做状态同步；执行器均在 finally 中回收。
- 分片测试前台 Maven 进程均已结束。子代理观察到的一个早于本轮的既有 Java 进程未由本任务启动，不作停止或冒称清理。
- 决策与已知边界详见[AI 出站与 Monitor 长连接的失败边界](../../.agents/notes/implemented/bug-fix/2026-12-16-ai-ssrf-and-ws-audit-hardening.md)，逐条根因见[第二轮缺陷记录](../bug-fix/20261216-后端审计缺陷记录-第二轮-AI与WebSocket.md)。
