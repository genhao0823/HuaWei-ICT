# Agent 笔记：告警诊断先审查再执行

状态：已实现

## 先说结论

项目告警可以生成一份诊断草案。草案使用告警详情里已经记下的健康版本和近 30 分钟发布，调用方不能另填发布编号或建议动作。开发者接受修复后，才从当时的健康提交建立编码任务。项目负责人接受回滚后，才提交回滚。只观察的草案不能接受。启用模型时，模型只能在这份名单里选择修复、回滚或观察；编号、提交或说明对不上，就退回按记录拼出的草案。没有启用模型时，草案仍由这些记录拼出。

## 问题

告警详情已经能看见当时的健康版本和近 30 分钟的发布，修复和回滚也会立刻执行。如果直接把模型输出当成修复任务，模型可以写下一个并不存在的发布，或者在人还没看过时就创建编码任务。现有的管理员诊断是只读的，并且按服务器而不是按项目告警工作，不能拿来创建修复任务。

## 决策

新表 `project_alert_diagnoses` 在起草时冻结发布编号、服务、提交和建议动作。建议规则只看这份详情：近 30 分钟里还有未成为当时健康版本的同服务发布，就建议修复；窗口内新成为健康版本、并且有上一健康版本，就建议回滚；否则只观察。

接受才调用原来的修复或回滚。传给它们的发布编号和说明取自草案，不取自这次请求。修复仍要指定开发或测试节点，回滚仍要项目负责人。拒绝只把草案标成 rejected。同一请求再记一次返回原记录。

`cloide.ai.enabled` 打开时，起草会把告警指标和这份发布名单交给现有的运维模型。模型调用在写草案的事务之外。它返回的发布编号必须是名单里的健康版本，回滚还要求该版本有上一健康版本。说明里如果出现名单以外的发布编号或提交，整份选择作废。作废、调用失败或没有配置时，`source` 仍是 `rules`。通过核对时 `source` 是 `model`，提交和服务名仍从名单抄过来，不从模型正文抄。节点日志不在这份名单里。

## 考虑过的备选方案

- 调用现有的管理员诊断接口，让它返回建议动作。那个接口按服务器读监控，不按项目授权读发布，而且约定只读。模型一旦写下发布编号，中控无法证明它来自告警详情。
- 起草时就创建编码任务，人再决定要不要合并。任务已经进入编码运行时，取消也留着文件事件，审查就晚了。
- 让调用方提交建议动作，中控只负责保存。那就不是从已记下的发布生成，调用方可以指向任意发布。

## 后果

- 人可以先读草案，再决定是否建立修复任务或回滚。拒绝不会产生这两类动作。
- 直接调用原来的修复和回滚接口仍然立刻执行。草案不是唯一入口。
- 没有启用模型时，文本由记录拼出。启用之后，模型也只能在已经冻结的发布里选择，不能自带发布编号。
- 节点日志没有交给模型。多个服务同时在运行、又没有近期发布时，规则草案不挑选其中一个去修复。

## 验证

- 中控：`sh ./mvnw -Dtest=OperationsTests test`
- 契约与文档：`node scripts/check-openapi.mjs`、`node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`、`node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`
- 计划：[告警诊断草案](../../../../docs/plans/20261215-告警诊断草案.md)、[模型选择](../../../../docs/plans/20261215-告警诊断的模型选择.md)

2026-12-15 02:09（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests test`，运维 10 项、模型出口 22 项通过。02:11 全量 1217 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次选择无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 250 篇通过。隔离 MySQL 上的 V80 没有在本机跑。测试里的模型选择是桩，没有访问外网。

## 适用范围

- `server/src/main/java/cloide/server/module/operations/AlertDiagnosisService.java`
- `server/src/main/java/cloide/server/module/operations/ModelAlertDiagnosisAdvisor.java`
- `server/src/main/java/cloide/server/module/operations/OperationsController.java`
- `server/src/main/resources/db/migration/V80__project_alert_diagnoses.sql`
- `docs/openapi/openapi-operations.json`
