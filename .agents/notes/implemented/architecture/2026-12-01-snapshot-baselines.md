# Agent 笔记：作业、编码任务与工作区共用快照基线

状态：已实现

## 先说结论

项目里的测试作业、编码任务和工作区可以引用同一份已经钉住的提交快照。调用方既可以只交快照编号，也可以继续只交节点本地仓库名和提交 SHA。中控在写成功记录之前先确认仓库绑定仍有效、目标节点已经同步好这份快照；对不上或还跑不起来时返回带现场信息的冲突，而不是先创建一条事后无法执行的记录。工作区改基线必须走单独接口，并检查运行代次与工作树是否干净。派发给节点的测试作业仍是原来的 `job.execute` v1 信封。工作区管理器在宿主机仓库上读取状态并上报，仓库钩子和节点令牌不进入这次检查。已跟踪的未提交差异按上限留给所有者查阅。未跟踪文件上报路径和 lstat 字节数，内容留在节点上，符号链接不跟随。同一快照上的工作区差异和编码文件改动可以一次读回，两边仍各记各的；同一路径会在 sharedPaths 点名，不复制任一边正文。

## 问题

A1 已经能钉住提交，A2 已经能把对应包同步到指定节点。但作业、编码任务和工作区创建时仍各自接收仓库名和 SHA，调用方可能指向尚未同步的提交，或与快照、已撤销的绑定不一致。工作区若在有未提交改动时被静默换成另一基线，会丢掉本地修改或让节点检出失败。

## 决策

三条创建路径共用 `SourceBaselineService.resolve`。只给快照时，中控读取快照的提交、绑定代次和 `repo_name`，并把作业/编码任务的 `repository` 填成该登记名。只给旧字段时行为与现网一致，不要求存在 A2 同步记录。新旧字段同时出现时，SHA 必须等于快照提交，仓库名必须等于 `repo_name` 或 `remote_id` 的十进制写法，否则返回 `SOURCE_BASELINE_CONFLICT`（40910）。携带快照时还要检查活动绑定和目标节点上状态为 `ready` 的同步记录，否则分别返回 `SOURCE_BINDING_INACTIVE`（40912）和 `SOURCE_SYNC_NOT_READY`（40911），`data` 里带快照、节点、同步状态等信息，并且不插入成功行。

工作区新建受管实例时可绑定快照，只用于填充空卷。已有工作区改基线走 `POST /api/projects/{projectId}/workspaces/{id}/baseline`。调用方须为工作区所有者或项目管理员，`expectedGeneration` 必须等于当前运行代次。已经绑定过基线或实际运行过的工作区，必须先通过 `POST /api/workspace-agent/{id}/working-tree` 上报当前代次且干净（无未提交修改、无未跟踪文件）的工作树；否则返回 `WORKSPACE_BASELINE_BLOCKED`（40913）。成功后写入新快照并递增运行代次；同一 `requestId` 在参数一致且结果仍有效时幂等返回，已被后续换基线取代则冲突。

受管工作区的管理器在每轮心跳之后检查配置里的宿主机 `repository` 目录。它执行 `git rev-parse` 和 `git status --porcelain=v1 -z`，把代次、40 位 HEAD、是否有已跟踪改动、未跟踪文件数量和至多 32 条路径发给上述接口。命令固定 `core.hooksPath=/dev/null`、清空 fsmonitor、禁止 SSH 和协议传输，并且使用一份不含节点令牌、也不读取用户 Git 配置的环境。没有提交、git 不可用、输出超过 256KiB 的前半段无法证明干净，或 5 秒内没有结果时，这一轮不上报。子模块使用 `--ignore-submodules=dirty`：提交或已跟踪内容变了算脏，子模块内部仅有未跟踪文件不单独挡住换基线。

已经记下提交的工作区，上报的 HEAD 必须等于这条基线的 `commit_sha`。不一致时换基线返回 40913，`reason` 为 `head_diverged`，`data` 同时给出 `recordedCommitSha`、`headSha` 和 `targetCommitSha`，并且不改快照、代次。还没有记下提交的空卷不比较 HEAD。

节点轮询 `GET /api/workspace-agent/{id}/runtime` 时会拿到当前 `commitSha`，未绑定为 null。管理器只在期望状态为 `running`、工作树干净且对象已在本地时执行 `git checkout --detach`。有本地修改时保留工作树。对象缺失时不上 IDE，观察状态记为 `failed`。`observe` 不检出。检出使用和状态检查同一套钩子隔离，节点令牌不进入 Git 进程。

`GET /api/projects/{projectId}/snapshots/{snapshotId}/edits` 把钉在这份快照上的工作区差异、编码任务里的 `change`/`approval` 文件内容，以及测试作业入队时的提交分列返回。不把三边合成一份差异：人的一侧是相对工作区 HEAD 的已跟踪统一差异，编码一侧是任务事件里的文件正文，测试一侧只是派发时写下的提交和退出码。节点协议没有另回传一份实际检出 SHA。补丁正文和作业日志仍留在各自的接口。项目成员都能看到编码文件改动和测试作业；其他开发者只能看到自己的工作区差异，项目管理员和平台管理员可以看到这份快照上的全部活动工作区。每边最多返回 32 条，单个任务最多 64 条文件改动，超出时对应的截断标记为 true。没有钉住这份快照的旧任务和旧作业不出现在这里。编码任务被取消后，取消前记下的文件改动仍出现在这次读取里；取消之后的新文件事件不会再写入。`sharedPaths` 列出当前调用者看得见的工作区与编码任务改过的同一路径，来源记为 tracked 或 untracked，不含文件正文。其他开发者看不到别人的工作区，因此也看不到那一侧的共享路径。列表超过 32 条，或工作区、编码任务、已跟踪差异、未跟踪文件有一边被截断时，`sharedPathsPartial` 为 true。

已跟踪的未提交修改另附一份相对 HEAD 的统一差异，应用层上限 65536 字符。超限、截断在半个字符上或不是合法 UTF-8 时，`diffTruncated` 为 true，调用方不能把正文当成完整原文。未跟踪文件另给至多 32 条路径和 lstat 字节数，内容不进中控，符号链接不跟随。旧管理器不上报大小时该字段保持未采集，不会写成空列表。外部 diff 命令和 textconv 不执行。工作区所有者、项目管理员或平台管理员用 `GET /api/projects/{projectId}/workspaces/{id}/working-tree` 读取；同项目其他开发者读不到。脏树换基线的 40913 在已经采集差异时带上同一份正文。换基线成功后清掉差异。旧管理器不上报该字段时，中控保持未采集，不会写成空差异。

迁移按表拆成 V54（作业）、V55（编码任务）、V56（工作区及换基线账本），均为可空列，不为历史行回填虚构快照。V65 再给工作区加上可空的差异正文和截断标记，同样不回填历史行。V67 增加可空的未跟踪文件大小 JSON，不回填历史行。作业和编码任务派发载荷仍只含解析后的仓库名与提交，不含 `snapshot_id`。

## 考虑过的备选方案

给 `job.execute` 增加带 `snapshot_id` 的新版本，能让节点自己再解析快照，但会迫使节点升级，也把“能否执行”的判断推迟到接单之后。扩展既有 `observations` 上报工作树，会改变旧 Agent 的契约。把同步检查也加到旧的仓库名加 SHA 路径，会破坏节点上已预登记仓库、尚无 A2 同步记录的现网用法。

在 IDE 沙箱里执行 `git status`：用户可写的仓库配置和钩子会在检查时生效。改为在宿主机对同一目录执行，并切断钩子、fsmonitor 和管理器环境。把未跟踪文件的正文也送进中控，能让冲突响应更全，但会把尚未准备提交的本地文件收走。只保存相对 HEAD 的已跟踪差异，并加上长度上限。把人的差异和编码改动合成一份补丁，会抹掉两边各自的基准：工作区差异相对当前 HEAD，编码内容在任务事件里按文件保存。一次读取把两份记录放在一起，并用 sharedPaths 点名同一路径，不生成第三份合并差异。

## 后果

调用方可以用一份快照在三种资源上对齐同一提交，失败时能根据错误 `data` 判断是来源冲突、绑定撤销还是同步未完成。代价是创建路径多了一次快照与同步查询；工作区改基线需要节点先上报工作树，旧 Agent 在升级前不能给已运行工作区换基线。旧的仓库名加 SHA 路径仍然不检查同步记录，误指向节点上不存在的提交时，仍会在执行阶段失败。管理器没有证明工作树时，换基线保持拒绝，不会把缺报告当成干净。差异正文使工作区行变大，所以单独设上限，并在换基线成功后清掉。同项目的其他开发者看不到这份正文。按快照并读时也沿用这条边界，并且不把编码补丁正文再复制一份到并读结果里。共享路径同样只带回路径和来源。列表有上限，超出的记录要回到各自的工作区或任务接口继续看。截断过的差异不能当成完整的共享路径清单。

## 验证

从仓库根加载 JDK 21 环境后，在 `server/` 运行 `sh ./mvnw -B -ntp test`，并运行 `node scripts/check-openapi.mjs`。聚焦用例包括 `SourceBaselineServiceTests`、`ProjectRunBaselineTests`、`WorkspaceBaselineTests`、`CodingBaselineTests` 和 `SourceBaselineGateTests`。2026-12-01 在本机得到 970 项测试全部通过，OpenAPI 17 份契约通过。计划与过程见[开发计划](../../../../docs/plans/20261201-A3统一快照基线.md)和[开发日志](../../../../docs/logs/20261201-A3统一快照基线.md)。本轮未跑真实 MySQL 迁移 IT。

2026-12-14 在 `deploy/workspace` 运行 `python3 -m unittest working_tree_test.py`，5 项通过。覆盖干净提交、已跟踪修改、未跟踪文件、重命名路径，以及用户 Git 配置和仓库 `core.fsmonitor` 都不会执行。没有启动 code-server，也没有做双机换基线。见[工作树上报计划](../../../../docs/plans/20261214-工作区工作树上报.md)。

同日在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=WorkspaceBaselineTests test`，7 项通过。其中 `retargetRejectsCleanTreeWhoseHeadLeftTheRecordedBaseline` 确认干净但 HEAD 偏离时返回 `head_diverged`，并保留原快照和代次。见[偏离提交计划](../../../../docs/plans/20261214-换基线拒绝偏离的提交.md)。

同日在 `deploy/workspace` 再跑 `python3 -m unittest working_tree_test.py`，9 项通过。`AlignCommitTests` 覆盖干净检出、脏树保留、对象缺失不移动 HEAD，以及 `post-checkout` 钩子不执行。运行时响应里的 `commitSha` 由 `WorkspaceBaselineTests` 核对，连同 `WorkspaceGatewayTests` 共 12 项通过。见[检出计划](../../../../docs/plans/20261214-换基线检出已记录提交.md)。

同日补上已跟踪差异的读回。在 `deploy/workspace` 运行 `python3 -m unittest working_tree_test.py`，12 项通过，其中包括差异不含未跟踪正文、超限截断，以及仓库 diff 驱动和 textconv 不执行。在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=WorkspaceBaselineTests,WorkspaceGatewayTests test`，13 项通过。`node scripts/check-openapi.mjs` 20 份通过，决策笔记 30 篇通过，文档链接 185 篇通过。见[差异计划](../../../../docs/plans/20261214-工作区已跟踪差异.md)。未跑真实 MySQL 上的 V65，也没有在双机上同时改同一文件。

同日在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=BaselineEditTests test`，3 项通过。覆盖同一快照下开发者只能看到自己的工作区差异、负责人能看到两边、编码补丁正文不进入并读结果，以及列表超出上限时保留截断标记。见[并读计划](../../../../docs/plans/20261214-同一快照的两份改动.md)。双机同时改同一文件仍然没有跑。

同日再跑 `sh ./mvnw -B -ntp -Dtest=BaselineEditTests test`，仍是 3 项通过，时间 2026-12-14 16:02（Asia/Shanghai）。这次覆盖失败作业保留退出码、入队提交与快照不一致时照实返回。`node scripts/check-openapi.mjs` 20 份通过，决策笔记 30 篇通过，文档链接 191 篇通过。见[测试作业计划](../../../../docs/plans/20261214-同一快照的测试作业.md)。真实节点上的作业日志没有核对。

同日 22:48 在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=WorkspaceBaselineTests test`，9 项通过。在 `deploy/workspace` 运行 `python3 -m unittest working_tree_test.py`，13 项通过。覆盖未跟踪文件的字节数、符号链接不跟随、正文不进上报，以及旧上报保持未采集。OpenAPI 20 份、决策笔记 30 篇、文档链接 201 篇通过。见[大小计划](../../../../docs/plans/20261214-未跟踪文件的大小.md)。真实 MySQL 上的 V67 和双机换基线没有跑。

同日 22:52 在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=BaselineEditTests test`，4 项通过。覆盖开发者只看到自己工作区上的共享路径、负责人看到两边、未跟踪路径单独标出来源、正文不进入共享路径，以及超过 32 条或差异被截断时 `sharedPathsPartial` 为 true。随后 `node scripts/check-openapi.mjs` 20 份通过，决策笔记 30 篇通过，文档链接 203 篇通过。见[共享路径计划](../../../../docs/plans/20261214-同一快照的共享路径.md)。双机同时改同一文件仍然没有跑。

同日 23:04 在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=CodingServiceTests test`，5 项通过。覆盖取消后已记下的文件改动仍可读取，新的文件、补丁、文本和成功收尾被拒绝，只有 `finished` / `cancelled` 能把任务收口。见[取消留痕计划](../../../../docs/plans/20261214-取消后保留已记下的改动.md)。随后 OpenAPI 20 份、决策笔记 30 篇、文档链接 207 篇通过。双机撤权没有跑。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/SourceBaselineService.java`
- `server/src/main/java/cloide/server/module/repository/BaselineEditService.java`
- `server/src/main/java/cloide/server/module/job/`
- `server/src/main/java/cloide/server/module/coding/`
- `server/src/main/java/cloide/server/module/workspace/`
- `server/src/main/resources/db/migration/V54__snapshot_baselines.sql`
- `server/src/main/resources/db/migration/V55__coding_snapshot_baselines.sql`
- `server/src/main/resources/db/migration/V56__workspace_snapshot_baselines.sql`
- `server/src/main/resources/db/migration/V65__workspace_tracked_diff.sql`
- `server/src/main/resources/db/migration/V67__workspace_untracked_sizes.sql`
- `docs/openapi/openapi-job.json`
- `docs/openapi/openapi-coding.json`
- `docs/openapi/openapi-repository.json`
- `docs/openapi/openapi-workspace.json`
- `docs/protocol/node-jobs-v1.md`
- `deploy/workspace/node.py`
- `deploy/workspace/working_tree_test.py`
