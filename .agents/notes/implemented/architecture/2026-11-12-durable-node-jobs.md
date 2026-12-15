# Agent 笔记：工程作业的持久确认与恢复

状态：已实现

## 先说结论

客户端通过项目 API 发起一次仓库测试，中控和节点用同一个作业编号记录整个执行。连接中断后，节点从本地账本取出原结果回传。若节点曾接单、进程退出时没有写下终态，中控显示“待核实”，值班人员先检查执行证据。

## 问题

测试可能已经完成，确认消息却因网络断开而丢失。此时新建一项同参数作业会再次运行测试，所得结果属于另一次执行。多个中控进程先后持有同一节点连接时，也需要知道谁有权处理当前回执。

## 决策

中控在 MySQL 保存项目、发起人、请求号、作业号、节点和固定提交。节点在已认证的 WebSocket 长连接上声明能力，中控派发前复核项目授权和节点分配。节点先将参数与接单状态同步到磁盘，再在隔离环境执行管理员登记的测试入口。同一作业和参数再次到达时，返回已有进度或终态。同一编号的参数有变化时拒绝执行。

中控持久化最终结果后确认收讫，节点重连时继续对账。例如运维看到成功回执丢失，应查询原作业号的日志和真实退出码。另行点击“启动测试”会产生新的执行记录。旧终端与模板命令继续使用各自协议。节点永久离线时，中控按作业截止（30 分钟）加 5 分钟宽限的定时扫描把仍未收敛的 dispatched/running/cancelling 作业落为 `uncertain` 终态（`next()` 依赖目标节点的活会话，此前这类作业会永久滞留并堵塞节点串行队列）；节点回归后的真实回执仍可覆盖核实（2026-11-16 补充，V52 索引支撑扫描）。

排队作业（`queued`）的截止也是创建后 30 分钟，由同一轮定时扫描直接取消，不依赖节点来取作业（2026-12-12 补充，后端审计 #18，V64 加 `cancel_reason` 列）。此前截止时间只在 `next()` 里判定，节点离线期间创建的作业会一直显示排队中。从未派发的作业不可能已经启动进程，所以到截止时间就可以直接取消，不需要 5 分钟宽限。

服务端自动请求取消时写入 `cancel_reason`：超过截止时间是 `deadline_exceeded`，发起人已不能在目标节点上运行是 `authorization_revoked`。用户取消和正常结束不写原因。已经在取消中的作业不被改写，它可能是用户发起的。

节点在开始执行前写下 `started`，在测试第一次产生输出时写下 `effect`。两笔都先进入节点账本，再以 `job.step` 交给中控。进度仍用 `job.log`，结束仍用 `job.result`。同一 `step_key` 的重放必须与第一次的阶段和说明一致，不能改写。作业进入 succeeded、failed 或 cancelled 后，中控只接受原样重放，不再接收新步骤。`uncertain` 表示回执还没到，仍可补记尚未超过 32 条上限的步骤。说明或步骤名一旦像密钥，整次拒绝，表里不留这一笔。

状态本身的变更另记一条事件，种类就是变更后的状态：`queued`、`dispatched`、`running`、`cancelling`、`cancelled`、`succeeded`、`failed`、`uncertain`。它和 `project_runs` 的那一次更新一起提交。事务回滚时，作业行和事件一起消失。同一请求号再次创建、终态原样重放、超时扫描再跑一轮，都不新增事件。说明只放取消原因。输出仍在作业行上，不抄进事件。

新作业在创建时冻结协议版本、参数摘要和截止时间。协议版本当前是 1，以后升级协议不回写历史作业。参数摘要是目标节点、仓库、提交和快照的 SHA-256，请求号不参与，因为请求号只用来识别同一次请求。截止时间是创建时刻加 30 分钟。扫描和派发看这个时刻。只改 `created_at` 不会让作业提前过期。V74 之前的作业没有截止时间，仍按创建时间加 30 分钟。节点的 `job.execute` 不增加字段，避免升级前已经接单的作业在重发时被节点当成另一份参数。

同一节点的派发权每次只给一个中控实例，租约 30 秒。持有者每次派发都续期。其它实例在到期前不能发出或重发。到期后接管的实例重发原来的作业，不另开一次。超时扫描不看这张租约，持有者停掉以后，过期的排队作业仍会被取消。

测试作业在创建时从节点分配冻结环境。同一项目的同一环境同时只派发一笔未终态作业，较早的先派发；另一个环境可以同时跑。节点后来改派到别的环境，不改变这笔作业排在哪条队列。`job.execute` 不增加字段，节点仍按原来的仓库、提交和截止时间执行。迁移前没有环境的作业不参加这条队列，仍只按自己的节点排队。同一环境同一服务的发布串行仍在发布代次上。

### 不要这样做

- 只在 `next()` 里判定截止时间。`next()` 由节点取作业时触发，节点离线时没有机会运行。
- 取消从未派发的排队作业时再等 5 分钟宽限。宽限是给可能已经在执行、只是回执丢失的作业用的。
- 给用户取消的作业补写服务端原因。`cancel_reason` 只表示服务端自动请求取消的原因。
- 把日志片段再抄进步骤表。步骤只回答「开始了没有、有没有已经发生的外部效果」。
- 在终态已经写下之后再追加步骤。迟到的新事实不能改写已经成功、失败或取消的作业。
- 把作业输出或密钥写进状态事件。事件只回答「状态变成了什么」，取消原因用既有的短枚举。
- 让超时扫描也等派发租约。持有者停掉以后，过期的排队作业必须还能被取消。

## 考虑过的备选方案

直接在终端重发命令实现简单，但远端无法据此辨认此前是否完成。消息队列的消费确认证明消费者收到消息，不能回答哪个 Git 提交实际执行、进程怎样退出。

排队作业超时后转 `uncertain`，与活跃作业一致。`uncertain` 的含义是「可能执行过，需要人工核实」，从未派发的作业不存在这种不确定性，转 `uncertain` 会让值班人员做无意义的核查，所以直接取消。

把每行日志都当成步骤会让 256 个片段变成另一份日志。因此步骤只有开始和外部效果。终态仍是 `job.result`，避免两套结束状态。未到达中控的步骤不在扫描时编造。

状态事件没有写入 `message_outbox`。那张出箱表投递的是指标，没有作业消费者。写进去会变成无人接收、反复重试的消息。节点仍用 `job.ready` 来取作业，丢失的进程内唤醒由下一轮取作业补上。环境级串行化仍不在这条事件里。

用一把全局锁让所有节点排队会把不相关的节点也卡住。租约按节点分，一个节点的派发权不影响另一个节点。租约不替代作业行锁：行锁避免同一行被两个事务同时改，租约避免两个中控实例同时对一个节点发出作业。

第二笔作业直接拒绝，同一环境就不能排队。一个节点本来就允许排上多笔、一次只派发最早的。环境也按这个办法。把环境写进 `job.execute` 会让已经接单的节点把重发当成另一份参数，所以环境只留在中控。

## 后果

中控重启后仍可取得同一次测试的结果。节点为此需要持久、可写且由单一 Agent 占用的账本卷。账本损坏时停止执行。人工删除在线账本会破坏去重依据。发布另有按版本与服务记录的执行器，未知外部效果需要按对应执行器的事实核实。

节点离线超过 30 分钟时，这段时间里创建的测试作业会被取消，节点恢复后不会补跑。用户看到的状态是「已取消」，原因写明超过了截止时间，需要重新发起。取消的作业不会给节点发任何指令。

## 验证

从仓库根执行，H2 加真实服务：

```sh
cd server && ./mvnw test -Dtest='ProjectRunServiceTests'
```

覆盖排队作业过了截止时间被扫描取消并带原因、未到截止时间的不动、队首取消后后续作业照常派发、用户取消不带原因、撤销授权和超过截止时 `next()` 写入原因、已在取消中的作业不被改写。

2026-12-15 00:04（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ProjectRunServiceTests,ProjectPermissionMatrixTests test`，18 项通过。排队中的作业不能记步骤。同一键重放保持第一次的阶段和说明，像密钥的说明被拒绝且不落库。成功之后的新步骤被拒绝。待核实的作业仍可补记，直到 32 条。见[作业步骤](../../../../docs/plans/20261214-作业步骤.md)。同一次核对里 OpenAPI 20 份（作业契约 6 个端点）、决策笔记 30 篇、文档链接 223 篇通过。

同日 00:04 用 Go 1.23.4 在 `agent/` 运行 `go test ./internal/jobs/`，通过。节点账本在终态前留下开始和第一次输出的外部效果，重连时先重放这两步再重放终态。本机自带的 Go 1.22.2 读不了 `go 1.23` 模块，所以这次使用单独下载的 1.23.4。MySQL 集成测试未跑。没有在真实节点上断线核对。

2026-12-15 00:16（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ProjectRunServiceTests,ProjectPermissionMatrixTests,MergeBuildTests,ProjectRunBaselineTests,SourceBaselineGateTests,MergeRunReconcilerTests,ReleaseProvenanceTests test`，55 项通过。回滚时作业行和状态事件一起消失。同一请求再次创建不补第二条。终态原样重放不新增。超时扫描再跑一轮，取消事件仍是一条，原因是 `deadline_exceeded`。待核实被真实成功回执覆盖后，事件依次是排队、派发、运行、待核实、成功。见[作业状态事件](../../../../docs/plans/20261214-作业状态事件.md)。同一次核对里 OpenAPI 20 份（作业契约 7 个端点）、决策笔记 30 篇、文档链接 225 篇通过。隔离 MySQL 未跑。

2026-12-15 00:23（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ProjectRunServiceTests,ProjectPermissionMatrixTests,MergeBuildTests,ProjectRunBaselineTests,SourceBaselineGateTests,MergeRunReconcilerTests,ReleaseProvenanceTests,ReleaseServiceTests,ArtifactMergeGateTests test`，74 项通过。新作业的协议版本是 1，参数摘要是 64 位，同一参数的另一个请求号得到同一摘要。只把创建时间拨回 3 小时而截止时间仍在将来时，扫描不取消。把截止时间拨到 1 分钟前，扫描取消并写下 `deadline_exceeded`。见[作业冻结参数](../../../../docs/plans/20261214-作业冻结参数.md)。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 227 篇通过。隔离 MySQL 未跑。节点执行帧没有改。

2026-12-15 00:27（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ProjectRunServiceTests,ProjectPermissionMatrixTests,MergeBuildTests,ProjectRunBaselineTests,SourceBaselineGateTests,MergeRunReconcilerTests,ReleaseProvenanceTests test`，57 项通过。一个实例派发之后，另一个实例在 30 秒内拿不到这节点的作业。过了 31 秒，后者重发同一作业，派发事件仍是一条。见[节点派发租约](../../../../docs/plans/20261214-节点派发租约.md)。隔离 MySQL 未跑。两台中控进程的真实切换尚未演练。

2026-12-15 00:56（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ProjectRunServiceTests,ProjectRunBaselineTests,SourceBaselineGateTests,MergeBuildTests,MergeRunReconcilerTests,ReleaseServiceTests,ArtifactMergeGateTests,ProjectPermissionMatrixTests test`，69 项通过。同一环境的后一笔作业在前一笔结束前不被派发，另一个环境的作业可以同时派发。没有环境的旧作业不挡住新作业。派发帧里没有环境。见[环境级作业串行](../../../../docs/plans/20261215-环境级作业串行.md)。同一次核对里 OpenAPI 20 份（作业契约 7 个端点）、决策笔记 30 篇、文档链接检查 233 篇通过。隔离 MySQL 未跑。

在隔离 MySQL 上验证 V64 的列定义，以及扫描与派发撞上同一行时扫描不会取消已派发的作业：

```sh
cd server && RUN_MYSQL_VALIDATION_TESTS=true ./mvnw -Pmysql-validation verify -Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ProjectRunMySqlValidationIT
```

数据库连接参数按 `server/README.md` 的说明通过环境变量传入。

## 验证

此前的 V50 双机验收由浏览器提交固定版本，丢弃终态确认并终止首个中控 JVM。第二个 JVM 接管后，观察到三次相同终态、三个日志分段、一个执行标记和退出码 0。此证据针对同一块节点账本上的仓库测试。[双机实测](../../../../docs/logs/20261112-中控跨JVM作业接管.md)

从仓库根执行下列命令。准备专用 Linux 中控与节点、相应架构的 Go Agent和候选 JAR，参数替换为实际测试配置。[夹具说明](../../../../scripts/api-test/README.md)

```sh
python scripts/api-test/run-project-jobs-e2e.py --central CENTRAL_ALIAS --worker WORKER_ALIAS --jar PATH_TO_SERVER_JAR --agent PATH_TO_LINUX_AGENT --capture-build --failover
```

## 适用范围

`agent/internal/jobs/`、`server/src/main/java/cloide/server/module/job/` 和[节点作业协议](../../../../docs/protocol/node-jobs-v1.md)。
