# Agent 笔记：告警诊断的应用观测

状态：已实现

## 先说结论

节点可以用已有节点令牌，为自身已分配的项目和环境上报三类应用观测：`error_rate`、`backlog` 和 `node_log`。告警诊断起草时冻结同一项目、同一节点、同一环境在告警前 30 分钟内已记下的观测到 `runtimeExcerpt`，并交给模型作为事实数据；节点日志在服务端脱敏后保存。开发者或告警诊断调用方仍不能自行提交错误率、积压或日志内容。

## 问题

告警诊断已经能冻结作业日志摘录、主机采样和恢复核验，但应用错误率、消息积压和节点本地日志没有进入中控，模型和审查者无法区分应用层故障与主机层问题。直接开放给普通成员写入数字会让调用方伪造证据；把原始节点日志直接落库或交给模型会扩大凭据和业务编号暴露面。

## 决策

- 表 `project_runtime_observations`（V101）保存 `observation_id`、项目、节点、环境、服务、`kind`、`numeric_value`、`log_excerpt`、`observed_at` 和 `created_at`。`observation_id` 唯一；窗口索引按 `(project_id, server_id, environment, observed_at)` 支持诊断读取。
- 唯一写入入口是节点令牌接口 `POST /api/release-agent/observations?serverId=…`，控制器复用既有 `AgentAuthenticationService.authenticate`；服务再检查 `project_nodes`/未删除节点分配，拒绝未分配给该项目的节点（403）。同一 observationId 重放且参数相同返回 `replayed`，参数变化返回 409，批量最多 50 条且事务提交。
- 数据有界：错误率 0–100 且最多 6 位小数；积压为非负整数且不超过 1e9；节点日志 1–4000 字符，复用 `DiagnosisLogExcerpt.redact` 脱敏后再存（凭据、Bearer、URL userinfo、UUID 和提交 SHA 被遮掉，并截断为单行）；观测时间不能领先当前 5 分钟或早于 30 天。
- 诊断只读当前项目、告警节点、告警环境、告警前 30 分钟内的观测，按种类最多各 3 条，拼成单行文本 `时间 类型 服务 值/脱敏日志`，总长不超过 1200，写入新列 `project_alert_diagnoses.runtime_excerpt` 冻结，重复请求返回原草案。其他节点、其他项目、窗口外记录和未上报应用观测都不会出现。
- `AlertDiagnosisAdvisor`、`AlertReleaseFacts` 和模型提示词增加 `runtimeExcerpt` 字段；模型仍只能在已记下的发布组里选择，不能把摘录当成发布编号。规则草案仍不调用模型。
- 不新增项目成员读取接口：观测通过诊断草案冻结结果供审查，节点上报只返回接收/重放计数，避免暴露原始节点日志。

## 考虑过的备选方案

- 允许项目开发者直接 POST 观测数值：会把可执行修复所依赖的证据变成可由调用方伪造的输入；只有持有节点令牌且节点已分配该项目的进程可写。
- 收到节点日志后原样保存/原文交付模型：可能包含数据库口令、Bearer token、路径和业务编号；统一复用作业日志脱敏规则，且不在诊断返回其他未脱敏字段。
- 把观测直接混入 `metricExcerpt`：主机指标已有固定宽表与窗口语义，混入会破坏现有测试和含义；独立 `runtimeExcerpt` 更清晰。
- 每个 kinds 拆成三列：模型和诊断只需一段有界事实文本，单列减少契约扩展；未来需要独立字段可再迁移。
- 在节点日志中保留任意长度：存储与模型窗口需要上界；服务端拒绝超过 4000 字符并截断到单行有界摘录。

## 后果

- 诊断可以同时展示应用错误率、消息积压和脱敏节点日志。2026-12-16 起 Go Agent 已提供显式清单开启的文件/回环 HTTP 数值采集和增量日志脱敏上报，见[节点采集信任边界](../architecture/2026-12-16-agent-runtime-observation-collector.md)；真实双机应用观测演练仍待验证，不能把本地测试当作真机验收。
- 观测表随后增加项目级保留策略；未配置保留天数的项目仍不会自动清理。观测时间有 30 天上报窗口，但不等于统一自动删除期限。
- 服务仍不接收应用层认证结果、日志路径或业务编号原文；这些不会进入诊断。

## 验证

`ProjectObservationTests` 覆盖节点令牌接口的上报、幂等重放、换参数 409、非法数值/项目拒绝与脱敏；`OperationsTests` 覆盖窗口/节点/项目隔离、脱敏后 `runtimeExcerpt` 冻结与模型事实传递；隔离 MySQL `ProjectObservationMySqlValidationIT` 覆盖 V101 结构、节点上报与诊断读取。详情见[开发日志](../../../../docs/logs/20261215-告警诊断的应用观测.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/operations/ProjectObservationService.java`
- `server/src/main/java/cloide/server/module/operations/ProjectObservationController.java`
- `server/src/main/java/cloide/server/module/operations/DiagnosisRuntimeExcerpt.java`
- `server/src/main/java/cloide/server/module/operations/AlertDiagnosisService.java`
- `server/src/main/resources/db/migration/V101__project_runtime_observations.sql`
- `docs/openapi/openapi-release.json`
- `docs/openapi/openapi-operations.json`
