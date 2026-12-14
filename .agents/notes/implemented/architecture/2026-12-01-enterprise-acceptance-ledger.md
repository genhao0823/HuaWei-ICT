# Agent 笔记：需求级企业签收账本与两种入口来源

状态：已实现

## 先说结论

A5 要求“从模板新建”和“导入已有工程”各完成一次订单需求并由企业签收。中控现在给每个仓库绑定代次记下入口来源（V59），并新增签收账本（V60）：开发者以一次 A4 合并运行为锚点登记需求，中控自己从库里汇总 PR、编码任务与人工审批、合并 SHA、测试作业、制品和各环境发布，列出缺口；项目负责人或平台管理员（不能是登记人本人）签收或驳回，签收时证据冻结并记下 SHA-256。模型、令牌用量和费用目前只能由登记人申报，响应中单独放在 `declared`，中控不核实。每次发布在证据里写明投递方式。健康的消费者不能把测试或生产的站点缺口关掉；没有尝试过消费者的服务不多出这个缺口。更早冻结、没有该字段的证据保持空，不改写成 `http`。

签收同时冻结这次测试报告的 SHA-256，覆盖退出码、终态报告和按序号排列的日志分段。原文仍留在作业上。更早冻结、没有该字段的证据保持空，不补算。签收之后改写作业，冻结的摘要不变。真实 GitHub、模型计费与双机发布仍要在企业试点中产生，本包不替代它们。

## 问题

验收设计要求每类入口独立记录原需求、操作人、snapshotId、实际 mergeSha、jobId、退出码、制品摘要、节点回执、模型标识、用量、计费依据和人工介入点。这些事实分散在 A1–A4 的多张表里：入口来源根本没有落库（模板新建和导入走同一张绑定表），发布溯源也不回填需求（`taskId` 恒为空）。如果让试点人员手工抄这些字段，数字容易抄错，事后也无法证明签收时看到的是哪一版证据。

## 决策

**入口来源记在绑定代次上。** `RepositoryService.connect` 只在新建代次时写 `entry_mode`：带 `requestId` 的模板新建写 `template`、模板全名与 `creation_request_id`；`/import` 写 `import`。已有绑定的重放和改名同步不改写。解绑后再导入同一仓库是新代次，按本次方式记录。V59 前的代次保持空值，证据里显示 `unknown`，不推测。

**签收记录以合并运行为锚点。** `POST /api/projects/{projectId}/acceptance-records` 要求同项目的 `mergeRunId`，一条合并运行至多一条记录。登记人需是项目开发者及以上。`requestId` 按 `(项目, 登记人, requestId)` 幂等，参数摘要不同就返回 409（费用按数值比较，标题去首尾空白）。

**证据由中控汇总，不收客户端提交。** 链路是：合并运行 → 绑定代次（入口来源）→ `project_github_pulls`（PR 与编码任务）→ `project_coding_decisions`（每次人工审批）→ `project_runs`（状态、退出码、检出提交）→ 该作业的 `project_artifacts` → 这些制品的 `project_releases`。任一环节缺失只写进 `gaps`，不抛错，签收人能看到完整现状。缺口码中 `merge_sha_unconfirmed`、`job_missing`、`job_not_succeeded`、`artifact_missing`、`artifact_commit_mismatch` 阻塞签为 `accepted`（返回 40915）；审批、测试/生产发布和申报字段缺失只列出，由签收人判断。`test_release_missing` 与 `prod_release_missing` 只看站点链接。某一环境已经有消费者发布、且其中没有健康发布时，另列 `test_consumer_release_missing` 或 `prod_consumer_release_missing`，同样不阻塞。新汇总的发布行带上 `delivery`。旧冻结 JSON 没有该字段时读出来保持空，不回写，也不改 SHA-256。

**测试报告以摘要进入签收，原文不另抄。** 作业终态 `output` 最长 8192，日志分段最多 256 段、每段最长 4096，进入成功、失败或取消后都不能再改。签收 JSON 若再抄原文，口令、路径和业务编号会进一份读者更广的冻结文档。`reportSha256` 用长度前缀把退出码、终态报告和按 `seq` 排序的分段钉在一起。没有作业时证据里没有这一项；有作业时新汇总一定带上摘要。旧冻结 JSON 缺这个字段则读出 null，不回写，也不改已经记下的 SHA-256。

**签收时冻结。** `POST .../{recordId}/sign-off` 需要项目负责人或平台管理员，且不能是登记人（40303）。服务在同一事务里 `SELECT ... FOR UPDATE` 锁住记录，重算证据，把 JSON 原文写入 `evidence_json` 并记录其 SHA-256，之后读取一律返回冻结版本，上游数据被回滚或改写也不影响。已签收的记录不能改；同一签收人以相同结论重放返回原结果，其他情况 409。

**发布溯源补上需求。** `ReleaseProvenanceService` 在找到合并运行后，用 PR 号反查 `project_github_pulls.task_id` 填出 `taskId`；PR 不是平台任务发起的就保持空。

### 正确做法

- 新增证据环节时，在 `AcceptanceService.collect` 里按项目归属查询，缺失时加缺口码并同步 OpenAPI 枚举。
- 需要“申报值”的字段放进 `declared`，并在契约里写明中控未核实。
- 跨项目访问一律走 `ProjectAccess`，让其他项目用户与不存在的项目得到同样的 404。

### 不要这样做

- 不要让客户端提交 mergeSha、jobId、制品摘要等证据字段；它们必须由中控从账本读出。
- 不要在签收后重新计算证据或允许改结论，也不要允许登记人自己签收。
- 不要为 V59 之前的绑定代次回填入口来源，或把申报的模型、费用当成已核实事实展示。
- 不要把测试报告原文抄进签收 JSON，也不要为更早冻结、没有 `reportSha256` 的证据补算摘要。

## 考虑过的备选方案

### 把入口来源放在 `project_github_repositories` 活动行

改动最小，旧的列表接口也能直接带出。但活动行在解绑时会被删除，重绑后无法区分两个代次各自是怎样接入的；签收证据需要的是“那次合并发生时的代次”，所以放在不可变的绑定历史上。

### 签收时直接引用 A4 的发布溯源接口

溯源接口以“一次发布”为单位，A5 签收以“一次需求/合并”为单位，后者要同时看测试和生产两次发布、编码任务的人工审批与失败作业。复用溯源会漏掉没有发布的失败场景，因此单独汇总。

### 证据只存摘要、读时重算

存储更省，但上游行被回滚或清理后就无法复现签收时看到的内容。冻结完整 JSON（MEDIUMTEXT）加 SHA-256 更符合审计要求，代价是每条签收多存几 KB。

### 任意一次健康发布都关掉站点缺口

改动最小，旧测试也不用分链接。但后健康的消费者会让签收人以为站点已经换成这次制品，而站点链接上仍可能是上一版。因此站点缺口只认非 `consumer` 的健康发布；消费者是否健康单独列出，没有尝试过就不列。

### 把终态报告和日志原文抄进签收 JSON

签收人不用再打开作业。但终态报告和日志里可以有口令、路径和业务编号，签收文档的读者比作业接口更广。原文已经在作业上，终态之后不可改。签收只冻结能对上这些字节的摘要。

### 只哈希终态 output，不带日志分段

终态报告只有 8192 字。节点交回的完整输出在分段日志里。漏掉分段，签收对不上当时的全文。

### 在制品上再存一列报告摘要

制品登记时作业已经成功，报告当时已经不可改。第二份摘要不增加新的冻结时刻。要钉住的是签收看到的那一版；签收前作业若被改写，应以签收当时为准。

### 由中控读取模型网关的真实用量

更可信，但 B1 统一模型出口尚未实现，节点各自持有模型凭据。现阶段只能申报，并在响应中明确区分。

## 后果

- 收益：两种入口的每次需求都有同一口径的可审计记录；签收不再依赖人工抄写，A5-01 权限矩阵可在 CI 中复跑。
- 代价：签收证据只到中控已知的事实为止。节点侧真实执行、模型计费和企业网络都要等试点补证；冻结 JSON 会随签收数量增长。健康的消费者不再代表站点已经发布；旧证据里空的投递方式不能事后补成 `http`。签收 JSON 多一个报告摘要，不随作业事后改写变化；旧证据里空的摘要不能事后补算。原文仍只在作业上。
- 重新评估的触发条件：B1 统一模型出口落地（改为读取真实用量）；需要多级会签或企业外部审批系统时。
- 2026-12-03 后续：B1 实测用量已作为 `measuredUsage` 进入证据，申报值保留并与实测比对，见[网关实测用量进入签收证据](2026-12-03-gateway-usage-in-acceptance.md)。

## 验证

从仓库根加载 JDK 21 环境，在 `server/` 运行 `sh ./mvnw -B -ntp test`，并运行 `node scripts/check-openapi.mjs`。聚焦用例：`AcceptanceServiceTests`（完整链路、冻结、幂等、自签拒绝、阻塞缺口、驳回、历史代次 unknown）、`ProjectPermissionMatrixTests`（A5-01 矩阵）、`GitHubIntegrationTests.bindingGenerationsRecordTemplateOrImportEntry`、`ReleaseProvenanceTests`。隔离 MySQL 用 `AcceptanceMySqlValidationIT`。实测命令、数字与时间见[开发日志](../../../../docs/logs/20261201-A5两种入口与企业签收.md)。

2026-12-15 03:44（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=AcceptanceServiceTests test`，20 项通过。03:45 的全量 `sh ./mvnw -B -ntp test` 跑了 1230 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与签收改动无关，其余没有失败。覆盖健康的消费者不关掉站点缺口、失败的消费者单独列出，以及更早冻结、没有投递方式的证据仍能读出且 SHA-256 不改。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 272 篇通过。隔离 MySQL 上的 `AcceptanceMySqlValidationIT` 没有在本机跑。真实试点签收没有做。

2026-12-15 04:33（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=AcceptanceServiceTests test`，21 项通过。04:34 的全量 `sh ./mvnw -B -ntp test` 跑了 1236 项，0 项失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次摘要无关。覆盖本作业的分段按序号进入摘要、别的作业的分段不进入、签收后改写终态报告和日志仍读出原摘要，以及更早冻结、没有 `reportSha256` 的证据仍能读出且证据 SHA-256 不改。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 286 篇通过。隔离 MySQL 上的 `AcceptanceMySqlValidationIT` 没有在本机跑。真实试点签收没有做。

## 适用范围

- `server/src/main/resources/db/migration/V59__repository_entry_origin.sql`
- `server/src/main/resources/db/migration/V60__project_acceptance_records.sql`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceController.java`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceService.java`
- `server/src/main/java/cloide/server/module/repository/RepositoryService.java`
- `server/src/main/java/cloide/server/module/release/ReleaseProvenanceService.java`
- `server/src/test/java/cloide/server/module/acceptance/AcceptanceServiceTests.java`
- `server/src/test/java/cloide/server/module/acceptance/ProjectPermissionMatrixTests.java`
- `server/src/test/java/cloide/server/module/acceptance/AcceptanceMySqlValidationIT.java`
- `docs/openapi/openapi-acceptance.json`
- `docs/plans/20261201-A5两种入口与企业签收.md`
- `docs/plans/20261215-签收按投递方式区分.md`
- `docs/plans/20261215-签收冻结测试报告摘要.md`
- `docs/logs/20261201-A5两种入口与企业签收.md`
- `docs/logs/20261215-签收按投递方式区分.md`
- `docs/logs/20261215-签收冻结测试报告摘要.md`
