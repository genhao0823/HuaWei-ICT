# Agent 笔记：告警诊断先审查再执行

状态：已实现

## 先说结论

项目告警可以生成一份诊断草案。草案使用告警详情里已经记下的健康版本和近 30 分钟发布，调用方不能另填发布编号或建议动作。开发者接受修复后，才从当时的健康提交建立编码任务。项目负责人接受回滚后，才提交回滚。只观察的草案不能接受。启用模型时，模型只能在这份名单里选择修复、回滚或观察；编号、提交或说明对不上，就退回按记录拼出的草案。没有启用模型时，草案仍由这些记录拼出。起草同时冻结一份作业日志摘录：只取同一项目、同一节点、同一环境在告警前 30 分钟内已经记下的日志，并去掉凭据、发布编号和提交。没有交回中控的日志不会出现。同一窗口里，告警节点已经记下的主机采样（CPU、内存、磁盘、负载）也随草案冻结。别的节点的采样、实时快照、应用错误率和消息积压不在其中。这条告警在告警节点上已经成功的恢复，只把种类、模式和计数冻结进草案。路径、键名、消息编号、订单编号和恢复点原文仍留在中间件作业上。告警时的健康版本和项目拓扑按站点链接与消费者链接分列，后健康的消费者不会把站点版本从这两份名单里拿掉。接受后的修复任务在提示里写明这条发布的链接，空的旧记录按 http。

## 问题

告警详情已经能看见当时的健康版本和近 30 分钟的发布，修复和回滚也会立刻执行。如果直接把模型输出当成修复任务，模型可以写下一个并不存在的发布，或者在人还没看过时就创建编码任务。现有的管理员诊断是只读的，并且按服务器而不是按项目告警工作，不能拿来创建修复任务。

## 决策

新表 `project_alert_diagnoses` 在起草时冻结发布编号、服务、提交和建议动作。建议规则只看这份详情：近 30 分钟里还有未成为当时健康版本的同服务发布，就建议修复；窗口内新成为健康版本、并且有上一健康版本，就建议回滚；否则只观察。

告警时的健康版本和项目拓扑按投递方式分列。`http` 与 `consumer` 各自保留代次最大的 healthy。后健康的消费者不再把站点版本从这两份名单里拿掉。未成为健康版本的发布若和某条链接同属一种投递方式，修复就从那条链接当时的健康版本出发；同链接没有健康版本时，才退回同服务的另一条链接。两条链接当时都在运行、又没有近期发布时，规则草案不挑选其中一条。模型看到的名单带上 `delivery`。旧发布按 `http`。

接受才调用原来的修复或回滚。传给它们的发布编号和说明取自草案，不取自这次请求。修复仍要指定开发或测试节点，回滚仍要项目负责人。拒绝只把草案标成 rejected。同一请求再记一次返回原记录。编码任务的提示从发布记录抄投递方式，不从说明正文猜。未记下或空白按 `http`。直接调用修复接口走同一段提示。

同一告警只接受一份可执行草案。第二份草案可以起草、可以拒绝，接受时仍是 drafted，不再建立修复任务或回滚。已经接受的那一份按原请求再提交，仍返回当时的记录。直接调用修复和回滚接口不走这个次数，人仍然可以另行处置。不按告警触发时间作废草案：审查可能晚于采集窗口，过期会把还没看完的记录变成不能执行。

`cloide.ai.enabled` 打开时，起草会把告警指标和这份发布名单交给现有的运维模型。模型调用在写草案的事务之外。它返回的发布编号必须是名单里的健康版本，回滚还要求该版本有上一健康版本。说明里如果出现名单以外的发布编号或提交，整份选择作废。作废、调用失败或没有配置时，`source` 仍是 `rules`。通过核对时 `source` 是 `model`，提交和服务名仍从名单抄过来，不从模型正文抄。

交给模型的还有这份摘录。摘录先脱敏再截断，所以口令不会因为只保留末尾而留下半截。摘录里的发布编号和提交会被换成占位符，模型即使照抄，也不能把它当成新的发布。环境为空的旧作业不进入摘录。摘录随草案冻结，同一请求再读仍是第一次写下的文字。主机采样同样只在起草时读一次并冻结，最多保留最靠近告警的 6 条。数字来自 `metrics` 表里该节点的历史行，不来自内存里的最新快照。

恢复核验也只在起草时读一次。范围是本项目、本告警、告警节点上已经成功且带证据的恢复，最多 6 条，按完成时间从早到晚。PostgreSQL 只写恢复条数和点恢复时被排除的条数，Redis 只写键的个数，RabbitMQ 只写已核验的消息条数。备份、失败的恢复、别的节点和别的项目不进入草案。

## 考虑过的备选方案

- 调用现有的管理员诊断接口，让它返回建议动作。那个接口按服务器读监控，不按项目授权读发布，而且约定只读。模型一旦写下发布编号，中控无法证明它来自告警详情。
- 起草时就创建编码任务，人再决定要不要合并。任务已经进入编码运行时，取消也留着文件事件，审查就晚了。
- 让调用方提交建议动作，中控只负责保存。那就不是从已记下的发布生成，调用方可以指向任意发布。
- 起草时向节点现拉日志。那是一次新的命令，不是已经记下的作业日志，也没法在审查时证明模型看见的就是当时交回的文字。
- 把作业日志原文交给模型。日志里的口令、作业编号和提交会被照抄进说明，要么泄密，要么让合法选择因为出现名单以外的编号而被整份作废。
- 把内存里的最新资源快照交给模型。那是起草这一刻的磁盘和进程，不是告警当时记下的采样，而且进程名不在授权给这份草案的指标里。
- 把恢复回执的整份 JSON 交给模型。里面有实例路径、归档路径、键名、消息编号、订单编号和恢复点原文。模型和审查说明不需要这些值，照抄还会把作业编号带进发布选择。
- 按告警触发后的一段时间作废草案。采集窗口是 30 分钟，人的审查往往更晚。用触发时间当截止，会把已经记下、还没看完的草案变成不能执行。次数限制只拦住第二次接受。
- 拓扑和告警详情继续只留全服务代次最大的一行。后健康的消费者会把仍留在站点链接上的版本说成已经换走。因此和节点活动版本一样，按链接各留一行。
- 只在草案摘要里写投递方式。接受后的编码任务提示仍不写，修复会把消费者健康版本当成站点缺陷。因此提示从发布记录抄链接。

## 后果

- 人可以先读草案，再决定是否建立修复任务或回滚。拒绝不会产生这两类动作。同一告警接受过一次之后，后来的草案还能读、还能拒绝，不能再执行。
- 直接调用原来的修复和回滚接口仍然立刻执行，也不受这一次限制。草案不是唯一入口。
- 没有启用模型时，文本由记录拼出。启用之后，模型也只能在已经冻结的发布里选择，不能自带发布编号。
- 模型能看见的日志只是已经交回中控、并且属于这条告警的项目、节点和环境的作业摘录。主机采样只覆盖这张宽表里的 CPU、内存、磁盘和负载。恢复核验只覆盖已经成功的计数。节点上没有交回的日志、应用错误率、消息积压，以及作业里的路径和业务编号，仍然不在。
- 多个服务同时在运行、又没有近期发布时，规则草案不挑选其中一个去修复。同一服务的两条链接当时都在运行时，也不挑选其中一条。
- 值班人员在拓扑和告警详情里能同时看到两条链接。修复草案写明投递方式。接受后的编码任务提示也写明这条发布的链接。回滚链没有改。

## 验证

- 中控：`sh ./mvnw -Dtest=OperationsTests test`
- 契约与文档：`node scripts/check-openapi.mjs`、`node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`、`node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`
- 计划：[告警诊断草案](../../../../docs/plans/20261215-告警诊断草案.md)、[模型选择](../../../../docs/plans/20261215-告警诊断的模型选择.md)、[作业日志摘录](../../../../docs/plans/20261215-告警诊断的作业日志摘录.md)、[主机采样](../../../../docs/plans/20261215-告警诊断的主机采样.md)、[恢复核验](../../../../docs/plans/20261215-告警诊断的恢复核验.md)、[接受次数](../../../../docs/plans/20261215-告警诊断的接受次数.md)、[修复任务写明链接](../../../../docs/plans/20261215-修复任务写明链接.md)

2026-12-15 02:09（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests test`，运维 10 项、模型出口 22 项通过。02:11 全量 1217 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次选择无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 250 篇通过。隔离 MySQL 上的 V80 没有在本机跑。测试里的模型选择是桩，没有访问外网。

2026-12-15 02:18（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests test`，运维 11 项、模型出口 22 项通过。02:19 全量 1218 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次摘录无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 252 篇通过。隔离 MySQL 上的 V81 没有在本机跑。摘录来自测试夹具里的作业日志，没有访问外网。

2026-12-15 02:24（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests test`，运维 12 项、模型出口 22 项通过。02:25 全量 1219 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次采样无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 254 篇通过。隔离 MySQL 上的 V82 没有在本机跑。采样来自测试夹具里的指标行，没有访问外网。

2026-12-15 02:31（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests test`，运维 13 项、模型出口 22 项通过。02:32 全量 1220 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次核验无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 256 篇通过。隔离 MySQL 上的 V83 没有在本机跑。核验来自测试夹具里的恢复回执，没有访问外网。

2026-12-15 02:37（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests test`，运维 14 项通过。02:38 全量 1221 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次次数限制无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 258 篇通过。这次没有新的迁移脚本。没有访问外网。

2026-12-15 03:18（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests,OpenAiCompatibleProviderTests,ProjectPermissionMatrixTests test`，41 项通过（运维 15、模型出口 22、权限矩阵 4）。消费者健康之后，告警详情和拓扑仍保留站点上的健康版本；失败的站点发布仍建议从站点健康版本修复。见[仍在服务的版本按投递方式分列](../../../../docs/plans/20261215-仍在服务的版本按投递方式分列.md)。同一次核对里 OpenAPI 20 份通过，决策笔记 31 篇通过，文档链接 264 篇通过。03:20 全量 1224 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次分列无关，其余没有失败。没有新的迁移。真实进程没有对照。

2026-12-15 04:14（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests test`，运维 17 项通过。消费者健康版本的修复提示写「投递方式 consumer」，空白旧记录写「投递方式 http」。04:15 全量 1234 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次提示无关，其余没有失败。同日 OpenAPI 20 份（运维 13 个端点）、决策笔记 31 篇、文档链接 282 篇通过。没有新的迁移。真实编码节点没有跑。

## 适用范围

- `server/src/main/java/cloide/server/module/operations/OperationsService.java`
- `server/src/main/java/cloide/server/module/operations/AlertDiagnosisService.java`
- `server/src/main/java/cloide/server/module/operations/DiagnosisLogExcerpt.java`
- `server/src/main/java/cloide/server/module/operations/DiagnosisMetricExcerpt.java`
- `server/src/main/java/cloide/server/module/operations/DiagnosisRecoveryExcerpt.java`
- `server/src/main/java/cloide/server/module/operations/ModelAlertDiagnosisAdvisor.java`
- `server/src/main/java/cloide/server/module/operations/OperationsController.java`
- `server/src/main/resources/db/migration/V80__project_alert_diagnoses.sql`
- `server/src/main/resources/db/migration/V81__alert_diagnosis_log_excerpt.sql`
- `server/src/main/resources/db/migration/V82__alert_diagnosis_metric_excerpt.sql`
- `server/src/main/resources/db/migration/V83__alert_diagnosis_recovery_excerpt.sql`
- `docs/openapi/openapi-operations.json`
- `docs/plans/20261215-修复任务写明链接.md`
