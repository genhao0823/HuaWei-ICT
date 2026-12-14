# Agent 笔记：仓库绑定代次与提交快照

状态：已实现

## 先说结论

平台为"这次开发、测试、发布用的是哪一份代码"建立了可查证身份：仓库按 GitHub 稳定 remote_id 识别并引入单调递增的绑定代次；开发者把允许分支钉住为不可变提交快照（ref、40 位提交 SHA、树 SHA、代次、策略版本、发起人、解析时间）。分支前移、改名、解绑重绑都不改写历史快照。读取快照漂移时，中控把账本上的提交和该分支此刻的提交放在一起返回。

## 问题

V44 的 `project_github_repositories` 只有活动行，解绑直接删行：没有代次、没有历史。仓库解绑后重绑给另一项目，旧项目在队列里的任务理论上可借新绑定继续。同时客户端创建任务/测试时自带仓库别名和任意 40 位 SHA，平台无法证明该提交来自本项目授权仓库的允许分支。分支是可移动引用，"测的是 main"在报告落盘后就无法回答指向哪个提交。

## 决策

新增 V51 四张表：绑定历史（`project_repository_bindings`，active 用可空列：1 活动、NULL 撤销，借唯一索引允许多个 NULL 保证同一仓库至多一行活动绑定且多个撤销代次并存）、来源策略（`repository_source_policies` 按 `(remote_id, policy_version)` 保留全部版本，乐观并发）、快照（`source_snapshots` 引用创建时的代次与策略版本）、幂等请求账本（`(项目,发起人,操作,requestId)` 唯一 + 参数摘要）。

解绑从删行改为软删（V44 活动行仍删除以保持旧客户端语义，绑定历史置 NULL 并记录撤销人）；GitHub webhook 的三类撤销（仓库移除、安装删除/挂起、仓库删除）同样软删。重绑生成 `MAX(generation)+1` 新代次；旧代次的快照保留审计但不能再创建新快照。改名按稳定 remote_id 核对后仅同步名称字段。

快照创建流程：鉴权（项目开发权限）→ ref ∈ 允许清单 → 调 GitHub 解析（事务外，网络等待不持库锁）→ `expectedCommitSha` 不符返回 40907 并携带当前实际 SHA（客户端可重读后显式接受）→ 事务内复核绑定代次仍有效后落库。幂等检查先于版本比较：响应丢失后的原样重放返回原快照，即使分支已前移；同键异参返回 40908。并发窗口内两个同键同参请求同时落库时，后到方 `DuplicateKeyException` 后的复核必须用 `FOR UPDATE` 锁定读（当前读）：普通 SELECT 沿用本事务先前读固定的 REPEATABLE READ 读视图，看不到赢家刚提交的账本行，会把同参重放误判为 40908（2026-11-16 修复，快照与策略更新两条路径同构收敛；H2 默认 READ COMMITTED 掩盖该差异，行为差异仅真实 MySQL 可复现）。

跨项目访问快照/refs/绑定一律 404，不区分"不存在"与"属于别的项目"，避免泄露其他项目的仓库与 ref 存在性。

`GET /api/projects/{projectId}/snapshots/{snapshotId}/drift` 在仓库仍绑定本项目时解析该快照的 ref，返回 `recordedCommitSha` 与 `currentCommitSha`。两者不同则 `moved` 为 true。快照行不更新。解绑后不再申请远端令牌，`reason` 为 `binding_inactive`，`moved` 为空。分支已删除沿用 `SOURCE_REF_NOT_FOUND`。远端暂时不可用沿用既有上游错误，不把失败写成“没有前移”。

同一响应里的 `conflicts` 点名仍钉在这份快照上的本地占用：工作树未采集或已脏的活动工作区、未结束的编码任务、未结束的测试作业。每项只有种类、标识、操作者和状态。开发者只看到自己的工作区；项目负责人看全部工作区。编码任务和测试作业仍按项目内已有读权限返回，因为这两类本来就可以在项目里分列查看。超过 32 条时 `conflictsTruncated` 为 true，多出来的不返回。这里不附带差异正文、提示词、主机名或作业输出，那些仍留在各自的读取接口。解绑后同样返回这份本地名单，因为名单来自本库，不需要远端。名单只是提示，不取消、不拦截仍引用旧快照的作业。

## 考虑过的备选方案

在 V44 上加 generation 字段：无法表达"同一仓库先后授权给多个项目"的历史，撤销后的行与新绑定行在单行结构里互相覆盖。V44 保持 remote_id 全局唯一绑定一个项目的约束不变（设计文档 A1 明确首版保留），代次历史另立新表，旧表继续作为活动行的兼容视图。

错误响应不携带数据、让客户端再调一次 refs：多一次往返且存在"再读又前移"的循环；直接在 40907 的 data 里返回 currentCommitSha 更省且语义完整。

分支前移时改写已有快照，或在没有新快照时不告诉调用方：快照要保持可审计，而分支可以在任何人再次钉住之前就已经前移。所以单独做一次只读对照，不生成新快照，也不拦住仍引用旧快照的作业。

把工作区差异、编码提示词或测试输出抄进漂移响应：调用方会在一次对照里拿到不该混在一起的正文。冲突名单只回答“谁还占着旧快照”，正文继续走原来的分列读取。

## 后果

旧客户端（列表、导入、解绑、PR）行为不变；解绑后 `project_github_pulls` 历史保留（原本也不删）。快照表只增不改，撤销代次的快照永久可审计。后续 A2（节点同步）按快照身份取回对象，A3（工作区/编码/测试共用基线）引用 snapshotId，A4（合并反查）以合并提交建快照闭环。

策略版本 0 是隐式默认（仅登记时默认分支），不落库；首次显式设置从版本 1 开始，`expectedPolicyVersion=0` 即可。

## 适用范围

`server/src/main/java/cloide/server/module/repository/`、`server/src/main/resources/db/migration/V51__repository_source_identity.sql` 与[仓库契约](../../../../docs/openapi/openapi-repository.json)。

## 验证

`SourceIdentityTests`（回环 GitHub HTTP 夹具 + H2，V44+V51）：A1-01 分支前移冲突且 data 携带实际 SHA、原样重放返回原快照、同键异参冲突；A1-02 跨项目 404 不泄露、解绑后旧快照 bindingActive=false 且禁止新建、重绑产生第 2 代次且历史不串联；策略乐观版本与幂等重放不产生新版本行；refs 读时观察与单次批量解析。2026-12-14 在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=SourceIdentityTests test`，18 项通过。其中 `pinnedSnapshotReportsLiveBranchWithoutRewritingHistory` 覆盖同一快照在分支前移后同时给出新旧提交、解绑后不再询问远端、重绑后继续对照、分支删除返回 40405。同日 `node scripts/check-openapi.mjs` 20 份通过，决策笔记 30 篇通过，文档链接 187 篇通过。见[漂移计划](../../../../docs/plans/20261214-快照与分支前移对照.md)。2026-12-14 23:09（Asia/Shanghai）再次运行同一测试，20 项通过：分支前移时列出自己的脏工作区、未采集工作区和只有未跟踪文件的工作区，不列出他人工作区、干净工作区、已结束的编码任务和已结束的测试作业；项目负责人能看到他人工作区；解绑且远端分支已删除时仍返回本库名单；33 个工作区只返回 32 条并标记截断。响应里没有提示词、作业输出和主机名。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 209 篇通过。见[本地冲突计划](../../../../docs/plans/20261214-分支前移时的本地冲突.md)。真实 GitHub 安装没有跑。既有 `GitHubIntegrationTests` 补加载 V51 后全绿是 2026-11-16 的记录，本轮没有重跑该类。

真实 MySQL 方言验证：`RepositorySourceIdentityMySqlValidationIT` 覆盖 V51 四表建表、可空 active 唯一键（多撤销代次共存且至多一行活动）、(remote_id, generation) 与幂等键唯一性、策略版本复合主键。该 IT 需 `RUN_MYSQL_VALIDATION_TESTS=true`、`DB_HOST=127.0.0.1` 与含 "validation" 的隔离库名，经 `./mvnw -Pmysql-validation verify` 执行。**2026-11-16 已在真实 MySQL 8.4.13 上运行通过（5/5）**：联调机一次性容器承载隔离库 `cloide_validation_a1`，SSH 隧道回本机执行，空库经 Flyway 全量迁移 V1–V51；结束后容器、镜像、隧道与临时口令均已清理。首跑暴露并修正了 IT 夹具的 INSERT 参数错位（active 占位符错吃 linked_by 值，H2 单测不经过该路径故未拦截），生产代码无此问题。
