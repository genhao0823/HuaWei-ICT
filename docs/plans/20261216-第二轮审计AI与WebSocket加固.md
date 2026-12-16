# 开发计划: 第二轮审计 AI 与 WebSocket 加固

**日期**: 2026-12-16
**状态**: 已完成

## 目标

针对第一轮后端审计附录 C 未深度覆盖的 `server/src/main/java/cloide/server/websocket/` 与 `server/src/main/java/cloide/server/module/ai/`，修复已确认的 R2-WS-01～04、R2-AI-01～07 共十一项安全与可靠性缺陷，补齐确定性单元/切片回归测试，并形成可追溯的第二轮缺陷记录、开发日志与长期安全边界决策笔记。

本轮不新增或修改 REST 端点与 WebSocket 帧契约，不修改 `pom.xml`，不提交或推送 Git。

## 任务清单

- [x] 修复 Redis monitor ticket 异常映射、内存 ticket 容量上限、Monitor 消息异常隔离和撤权扫描隔离、订阅 Map-of-Maps 原子更新。
- [x] 禁止 AI 两种 Provider 自动跟随 302 重定向，补齐特殊用途地址段拦截，并对齐 Spring AI 异常、空值和响应字节限制。
- [x] 修复只读工具缺少 `serverId` 时 NPE，诊断/问答异常退出时审计状态不收敛，以及问答错误降级白名单。
- [x] 隔离邮件、钉钉、Webhook 通知失败，清洗收件人；收敛重复告警解释投递并回填健康报告 ID。
- [x] 为上述行为新增或扩展回归测试，确保测试不依赖真实外部网络、裸 sleep 或无界等待。
- [x] 形成第二轮缺陷报告，更新第一轮附录 C 交叉链接，并补齐开发日志与已实现决策笔记。
- [x] 使用环境变量中的 JDK 21 执行受影响测试、`test-compile`、全量 `mvn test`（附指定 `argLine`）、决策笔记、文档链接、OpenAPI 与 `git diff --check` 校验。

## 预期时间

预计在 1 个工作日内完成实现、回归、审计文档与全量验证。

## 依赖关系

- R2-AI-04 的问答审计收尾依赖 R2-AI-05 先明确可降级错误集合，避免把策略拒绝错误再次吞掉。
- R2-AI-07 的健康报告 ID 回填同时服务接口响应与健康报告通知载荷，需共同回归。
- R2-AI-01 的共享无重定向工厂须兼容 `OpenAiCompatibleProvider` 现有测试构造器与 `preserveBuilderFactory` 路径。
- 所有 Java 验证依赖当前环境 `JAVA_HOME` 指向的 JDK 21，并复用仓库既有 Maven、JUnit 5、Mockito 与 H2/切片测试基础设施。

## 备注

审计结论以当前工作区源码与实际运行为准。安全日志不记录 ticket、凭据、上游 URL 秘密参数或模型正文；并发测试必须显式控制启动、同步、释放、终止并使用有界等待。
