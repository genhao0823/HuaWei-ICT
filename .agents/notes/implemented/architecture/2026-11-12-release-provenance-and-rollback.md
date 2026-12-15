# Agent 笔记：构建来源、跨环境发布与应用回滚

状态：已实现

## 先说结论

测试和生产使用同一份带摘要的制品。生产部署要求制品来自已登记的构建节点，并已在该服务的同一条链接上健康发布。测试里只健康了消费者，不能把这次制品提升成站点生产。回滚以新的发布代次切回上一健康版本，生产请求和已发生的业务事务保留各自记录。HTTP 站点和后台消费者使用各自的链接：消费者发布失败时，站点活动链接留在原地。读节点活动版本时，两条链接各保留自己代次最大的健康发布，后完成的消费者不会把站点版本从这份名单里拿掉。发布溯源、路径对照和按提交反查也写明冻结的投递方式，同一提交的两条链接不再看起来是同一次部署。节点认领只返回与执行器同一条链接的发布，未声明时只返回 HTTP，站点执行器不会把排队中的消费者发布记成失败。每条链接可以各有一笔未终态发布，消费者还在切换时不再挡住站点的下一版。同一条链接上的第二笔仍会拒绝。节点登记制品时同时冻结当时上报的工具链标签。人工上传、未上报和标签不合法保持空。节点后来更换工具链不会改写旧制品。签收时冻结测试报告摘要，原文留在作业上。

生产新发布还要一份未过期的授权。它绑定制件、目标节点、配置版本、迁移声明和链接，有效期由签发人给出，最长 24 小时。换了其中任何一项就对不上，过期也不能再开新代次。已经排队的那一代不受后来过期影响。回滚不把上一版重新批一次。测试和开发发布不走这道门。

服务在这个环境记下了中间件依赖之后，新的发布还要有一次 24 小时内拨通的检查。拨测节点必须仍分配在这个环境。最近一次失败不能用更早的成功代替。没有依赖的服务不走这道门。回滚也不看它。

超过同一时限仍无人认领的排队发布由扫描取消，证据写明没有下发。已经认领的仍进入待核实。同一请求重放不会再排一笔。

## 问题

同一提交重新打包可能得到不同字节，登记人关联一个成功的测试作业也不能证明所上传的文件由该作业生成。部署后已有订单继续变化，遇到坏版本时直接恢复整库会抹去发布后的合法交易。

## 决策

可信节点从本次隔离构建收集输出。中控核对项目、作业、来源节点和固定提交，将制品按 SHA-256 摘要寻址。人工上传的来源单独显示，可用于测试环境核查。生产提升要求构建节点来源和对应服务的测试健康记录。执行器在目标节点核对内容摘要及独立签名，运行候选探针，并持久化实际结果供重送。

按项目、环境、服务串行分配发布代次，分别记录目标节点与上一健康发布。失败时恢复原活动版本，恢复结果无法证实时标记待核实。应用回滚通过常规发布路径执行，业务数据的修复另有独立的恢复记录。

节点上传制品时，把该节点当时上报的 `arch` 记在制品上。人工上传和未上报保持空。发布和回滚在增加代次之前比较这份冻结值和目标节点当前报告：两边都有且不相等时返回 `architecture_mismatch`，不插入新发布，当前健康版本继续留在账本上。任一侧为空则放行，避免把历史制品或尚未报告能力的节点当成架构冲突。比较用节点上报的原文字符串，不做 `x86_64` 与 `amd64` 的别名。

同一次登记也把 `toolchains` 按上报顺序冻成 JSON 数组。没有这份数组、超过 32 个、任一标签不合法或 JSON 损坏时留空，不因此拒绝已经构建完的制品。空数组表示节点明确上报过、当时没有标签，之后补报标签也不回填。重复上传同一作业的同一摘要仍返回第一次写下的标签。人工上传不抄工具链。发布和回滚不按工具链拒绝。完整测试报告不在这次。

暂停按项目、环境、服务记一行。按下暂停后，新的发布和回滚在增加代次之前返回这份暂停记录，当前健康版本保持不变。同一 requestId 的重放仍返回已经创建的发布。已经排队的发布继续由节点认领和回报，避免暂停把进行中的切换冻住。解开暂停删掉这一行。其他服务不受影响。

库结构只按发布上的声明排序：none、expand、contract。没有健康的 expand 时拒绝 contract。最近一次健康的结构声明是 expand 时，兼容窗口开着，回滚应用仍然允许。这份声明变成健康的 contract 之后，窗口关上，回滚被拒绝，当前健康版本留下。失败的 contract 不算关上窗口。回滚行自己的声明是 none，不把已收缩的结构改回去。中控不执行这些 SQL，也不记录备份字节。

环境配置按项目、环境、服务发版本。发布若指明版本，就冻结这个 ID；缺省保持空，不自动改成当时的最新版本。之后再发新版本，不改写已经记下的发布。回滚沿用被恢复的那次发布的配置版本。测试配置不能拿去发生产。条目里的名字或值一旦像密钥，整次发布拒绝，表里不留那次内容。密钥引用只存名字。正在执行的目标节点才能读到这份冻结配置。

生产提升只认同一条链接上的健康测试发布。测试里的消费者不能代替站点，站点也不能代替消费者。不满足时在增加代次之前返回 `test_link_missing`。链接对上了但制品没有构建节点来源时，仍返回原来的空冲突。回滚不走这条检查，`previousHealthyId` 也不按链接重算。

生产新发布在这些检查之后还要一份未过期授权。签发只接受 `prod`。有效期必须晚于现在，并且不超过 24 小时。同一请求重放返回原行，不把有效期顺延。对上的是制品、节点、配置版本、迁移声明和链接；缺一则 `authorization_missing`，过期则 `authorization_expired`，两种都不增加代次。配置为空和指定了版本不是同一份授权。回滚不消费授权，否则坏版本要等再批一次才能撤。测试和开发保持原来的负责人权限。

依赖检查放在授权之后。只看这个环境、这个服务已经记下的依赖。最近一条检查是 `succeeded`、结果为接通、`finished_at` 晚于现在减 24 小时，并且 `app_server_id` 仍分配在这个环境，才增加代次。没有记录、还在排队、结果不确定、超过 24 小时，或拨测节点已经移走，都是 `dependency_unverified`。最近一条是失败，是 `dependency_unreachable`。别的服务的依赖不影响这次。同一请求重放在这道门之前返回。回滚跳过，否则检查一过期就撤不回上一版。拨测仍由站点节点执行，不要求它等于这次发布的目标节点。没有新增列，证据留在原来的检查行上。

一次发布在创建时冻结投递方式，缺省是 `http`。`http` 切换站点活动链接。`consumer` 只接受 `java-jar`；静态包在增加代次之前返回 `consumer_requires_jar`。执行器只在本机配置与这次发布同为 `consumer` 时切换 `consumer` 链接和消费者单元，不移动 `active`。两边不一致时，在下载制品和切换之前失败。回滚沿用当前健康发布的投递方式，把上一健康制品装回同一条链接。未声明的旧发布保持 `http`，不会改去动消费者链接。

节点活动版本按链接分列。`active` 只表示 `http` 里代次最大的 healthy，`consumer` 只表示 `consumer` 里代次最大的 healthy。`inflight` 只表示站点上的未终态，`consumerInflight` 表示消费者上的未终态。两条链接可以同时各有一笔。这份名单不改回滚时上一健康发布的选取。缺省和旧发布都落在 `http`。

节点认领后失联时，applying 不能只靠节点回执离开，否则该服务的发布和回滚会被一直拒绝。中控每 30 秒扫描一次，把超过 `cloide.release.applying-timeout-minutes`（默认 30 分钟）仍是 applying 的发布转为 uncertain；之后节点的三种回执都能覆盖它。同一时限内仍是 queued 的发布直接取消：节点从未拿到它，不能把它留成待核实，否则这条链接一直被占住。同一 requestId 重放仍返回这行已取消的发布，要换一个请求才能再排。人工核实后可以取消作废 uncertain，作废后该服务才能重新发布。被作废的发布收到迟到回执只记一条 `late_receipt` 事件，不改状态：节点执行器每轮先补报未确认回执，拒绝会让它停在补报上，不再领取任何新发布。

## 考虑过的备选方案

为每个环境重建一次可以嵌入不同配置，但生产字节与测试样本会发生分歧。仅登记上传操作者和源码 SHA 会把人工替换文件误认为节点生成的同一制品。应用异常时恢复整库虽然能还原旧结构，却可能同时丢失后续订单。

把 GitHub 比较接口里的补丁正文存进发布响应：一次差异可能超过中控愿意读入的大小，而且发布账本要回答的是“相对上一健康版动了哪些路径”，不是再保存一份源码。路径名单因此丢掉 `patch`。两个活动绑定都能对上仓库名时不猜其中一个，否则会把另一个仓库的路径安到这次发布上。

发布时再去读源节点当前的 `arch` 会让节点后来换镜像改写所有旧制品。因此架构在登记时冻结。未上报的一侧不猜测成某一种架构，也不因此拒绝发布。

登记后再读当前工具链，会让节点后来换镜像改写旧制品。因此和架构一样在登记时冻结。不把整份能力 JSON 抄进制品，里面还有磁盘和仓库名单。坏标签不截成一份更短的名单，整份按未上报。完整测试报告仍留在作业日志上，不在这次另存一份。

要回答“这个节点现在跑的是哪一版”，只看当前仍分配在该环境的节点。`http` 和 `consumer` 各自取 healthy 里代次最大的一行。一条链接上的新健康代次不抹掉另一条仍在服务的版本。同一条链接上更早的 healthy 留在发布历史里。queued、applying、uncertain 仍是该服务唯一的候选，并标明要切换的链接，这样正在切换的包不会被说成已经在服务。失败和取消不进这份名单，探针正文也不进。把同一条链接上的每一条 healthy 都标成活动版本，会让回滚之后的旧代次看起来仍在对外服务。若全服务只留代次最大的一行，后健康的消费者会把仍留在站点链接上的版本从名单里拿掉。因此两条链接分开取。回滚链不按投递方式拆开。

暂停若连已经排队的发布一起停掉，节点会停在补报或认领上，该服务再也走不完这一代。因此暂停只拒绝新代次。用一个布尔列默认 false 来表示暂停，缺省请求体会把暂停解开，所以未暂停是没有行，恢复就是删掉这一行。

把 contract 当成缺省会让旧客户端的普通发布无法回滚。因此缺省是 none。窗口不按日历关闭，只由下一次健康的 contract 关闭；中控没有执行迁移，不能用时间假装结构已经收缩。

把密钥值放进配置表，读取发布的人就会看到口令。因此密钥只有引用名。把“未指定配置”当成最新版本，会让排队中的发布在新配置发出后改绑。因此未指定就是空，绑定的 ID 不再变化。

把 `runtime.env` 放进版本目录，静态站点的网站根就会把这份文件发出去。因此配置留在状态目录。每代去改已经装好的单元文件，会让安装方准备的端口和探针路径被执行器重写。一个发布账户只跑这一个服务，所以只更新该用户服务管理器的环境。

测试环境任意一条链接健康就允许提升到生产的另一条链接。消费者探针通过就会把从未在站点上健康过的制品送进生产站点。因此提升必须对上同一条链接。人工上传没有构建节点来源时仍返回原来的空 409，不和链接缺失混成同一个原因。

站点执行器不声明链接时若能领走排队中的消费者发布，投递不符会在下载前把它记成失败，消费者执行器再也领不到这一代。因此认领按链接过滤。未传 `delivery` 只返回 HTTP。

认领分开之后，若整个服务仍只允许一笔未终态，排队或正在切换的消费者会挡住站点热修，而站点执行器又领不走那一笔。因此未终态改成每条链接一笔。同一条链接上的第二笔在增加代次之前拒绝。代次仍按项目、环境、服务串行分配。暂停、兼容窗口和 `previousHealthyId` 不按链接拆开。

让整个服务继续只有一笔未终态。认领已经不会领错，但消费者还在 applying 时站点发不出下一版。因此改成按链接各一笔。不把同一条链接也放开，否则两个执行器会抢同一条链接的两代。

让消费者和 HTTP 共用 `active`。一次消费者探针失败就会把正在服务的站点切走。因此消费者使用 `consumer` 链接。把投递方式留到认领时再读最新配置，排队中的发布会被后来的修改改道。因此在创建时冻结。缺省若是 `consumer`，旧的站点发布会去动消费者链接。因此缺省是 `http`。

溯源、路径对照和按提交反查若继续不写投递方式，同一提交的站点和消费者会看起来是同一次部署。因此这三次读取都带上 `delivery`。路径对照同时写明上一健康发布的链接；上一笔缺失时不编造。回滚仍用创建时记下的上一健康制品，不按链接重算 `previousHealthyId`。

把授权塞进同一次发布请求。换包时只要再发一次请求就等于自己批了自己，有效期也无从单独失效。因此授权是单独的一行，发布时去对。

只靠平台管理员身份放行生产。身份不过期，换制品、换节点或改迁移声明都不用重新批。因此授权把这几项和 24 小时有效期钉在一起。

回滚也要一份新授权。坏版本已经在生产上，再等一次签发才会撤。因此回滚沿用原来的负责人加管理员路径，不消费这份授权。

没有依赖也要求先拨通。那样第一笔发布无法创建，现有没有依赖的服务也会被拦住。因此只在已经记下依赖时才看检查。

要求拨测节点等于这次发布的目标节点。连接检查在站点还在时总是拨站点那台，消费者发布就永远对不上。因此只要求拨测节点仍分配在这个环境。

回滚也要一份未过期的拨通记录。检查一过期，坏版本就撤不回来。因此回滚不看这道门。

把没人认领的排队也转成 uncertain。节点根本没拿到这次发布，待核实会让这条链接继续被占住，看起来又像是外部效果可能已经发生。因此超时的 queued 直接取消，applying 才进入待核实。

## 后果

发布审查可以回查作业、字节、目标和实际健康回执。节点登记的制品还带上当时的工具链标签；人工上传和未上报的为空。更换工具链不会改写已经入库的制品。给定一次发布，可以对照它和同一节点上一次健康发布的提交，并点名变化路径和两边的投递方式；给定一个提交，可以列出本项目里用过它的环境、服务和链接。补丁正文留在 GitHub，探针正文也不进这两次读取。仓库当前没有唯一的活动绑定时，只返回两个提交，不去问远端。企业需要维护可信构建环境、签名密钥和健康探针。已有证据覆盖签名静态站点的真实切换。Java 长进程与消息消费者交接、跨物理节点滚动切流及业务数据库兼容性需要各自的运行证据。

超时扫描让卡住的发布可见、可处理，代价是慢发布会被转成待核实，需要人工看一眼；部署确实很慢的环境应调大时限。作废只改中控记录，不回滚节点上已经切换的版本，实际状态以人工核实为准。配置版本在中控冻结。执行器把非密钥项和密钥引用名写到版本目录外的 `runtime-config.json`、`runtime.env`，并按代次留在 `process-configs`。Java 重启前交给该发布账户的 systemd 用户管理器；引用名不是密钥值。像密钥的名字或值在写文件前拒绝。静态站点不调用 systemctl。一个发布账户只跑这一个服务，所以用 `set-environment`，不改已经装好的单元文件。真实环境上两个环境跑同一制品仍未核对。

生产新发布没有未过期且对象相同的授权时，不增加代次。测试和开发不受这道门影响。回滚不要求把上一版重新批一次。已经创建的发布在授权过期后重放，仍返回原来的那一代。

已记下依赖的服务，没有 24 小时内拨通的检查时不增加代次。没有依赖的服务不受影响。回滚不看这道门。已经创建的发布在后来的失败检查之后重放，仍返回原来的那一代。

无人认领的排队发布超过时限后被取消，这条链接可以再排新的请求。同一 requestId 仍返回已取消的那一行。已经认领的发布不会被这次扫描直接取消。



消费者和站点的链接已经分开。生产提升也不能跨链接。站点执行器认领不到消费者发布，未声明链接的旧执行器也只领 HTTP。每条链接可以各有一笔未终态发布，同一条链接上的第二笔仍被拒绝。中控不探测消费者进程，健康与否仍以节点回执为准。活动版本名单可以同时看到两条链接上仍在服务的版本，以及各自的未终态。真实节点上的消费者交接、不停机切换和多节点切流仍未做，名单也还没有和真实进程对照。

## 验证

V50 双机实测从 ARM64 节点收集 10,240 字节静态包，首次上传确认丢失后仍返回同一制品 ID。相同制品成功由测试提升到生产，人工上传包即使在测试环境健康，进入生产时也返回 409。坏候选回到原活动页，显式回滚产生新代次。[签名发布及回滚实测](../../../../docs/logs/20261112-签名静态制品发布双机验收.md)

超时扫描、作废和迟到回执只有 H2 单测证据：在 `server/` 运行 `./mvnw test -Dtest=ReleaseServiceTests`，`voidingUncertainReleaseUnblocksServiceAndLateReceiptsOnlyLeaveEvents` 与 `staleApplyingSweepMarksUncertainWithoutLoginPrincipalAndNodeEvidenceStillWins` 两条用例。节点真实失联后作废、再补报回执的真机场景尚未单独演练。

2026-12-14 23:20（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseProvenanceTests,GitHubComparePathsTests,ProjectPermissionMatrixTests test`，13 项通过。发布对照会丢掉补丁正文和越界路径；没有上一健康版、提交相同、仓库未绑定或绑定不唯一时不调用 GitHub。超过 2 MiB 的比较响应标记 `diff_too_large` 并不再解析。按提交反查只返回本项目的发布，超过 32 条截断。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 211 篇通过。见[变化路径计划](../../../../docs/plans/20261214-发布的变化路径.md)。真实 GitHub 比较没有跑。

2026-12-14 23:30（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ArtifactMergeGateTests,ProjectPermissionMatrixTests test`，16 项通过。amd64 制品发到 arm64 节点时返回 `architecture_mismatch`，发布表保持为空；同一架构可以发布。目标节点后来改成 arm64 后，回滚同样被拒绝，当前健康版本和代次不变。节点上传记下登记时的 amd64，之后能力报告改成 arm64 不会改写该制品。人工上传的 `sourceArch` 为空。见[架构预检计划](../../../../docs/plans/20261214-发布的架构预检.md)。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 213 篇通过。双机现场没有跑。MySQL 集成测试未跑，迁移只增加可空列。告警回滚夹具原先没有 `source_arch` 列，发布前的架构读取会让该请求变成 500。2026-12-14 23:36（Asia/Shanghai）补上 V50 与 V68 后，`sh ./mvnw -B -ntp -Dtest=OperationsTests test` 3 项通过。

2026-12-14 23:34（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests test`，12 项通过。正在切换时活动版本仍是上一健康代次，失败候选离开后活动版本不变，回滚健康后活动版本换成新代次。其他项目的发布不出现在本项目节点上。已删除节点不再列出。超过 32 个节点截断。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 215 篇通过。见[节点活动版本](../../../../docs/plans/20261214-节点上的活动版本.md)。没有对照真实节点进程。没有新迁移，MySQL 集成测试未跑。

2026-12-14 23:43（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests,OperationsTests test`，16 项通过。暂停后新的发布和回滚返回同一份暂停记录，代次停在已完成的那一代；已经排队的发布仍被认领并回报健康。恢复后回滚分配新代次。另一个服务在暂停期间仍可发布。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 217 篇通过。见[发布暂停](../../../../docs/plans/20261214-发布暂停.md)。MySQL 集成测试未跑。没有在真实节点上按下暂停。

2026-12-14 23:49（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests,OperationsTests test`，17 项通过。没有健康扩展时收缩被拒绝且发布表保持为空；扩展健康后窗口开着，窗口内的应用回滚仍然成功。失败的收缩不关窗口。收缩健康后回滚被拒绝，代次停在该收缩发布。向前发布新制品仍然可以。见[兼容窗口](../../../../docs/plans/20261214-发布的兼容窗口.md)。同一次核对里 OpenAPI 20 份、决策笔记 30 篇、文档链接 219 篇通过。MySQL 集成测试未跑。没有在真实库上执行扩展或收缩。

2026-12-14 23:55（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests,OperationsTests test`，19 项通过。像密钥的配置名和值被拒绝且配置表保持为空。同一制品在测试和生产冻结了不同的配置版本，测试配置不能拿去发生产。新配置不改写已记下的发布，回滚沿用被恢复发布的版本。认领前和回报后节点读不到配置，别的节点也读不到。见[环境配置](../../../../docs/plans/20261214-环境配置版本.md)。同一次核对里 OpenAPI 20 份（发布契约 21 个端点）、决策笔记 30 篇、文档链接 221 篇通过。MySQL 集成测试未跑。当时发布进程还没有把配置写进进程。

2026-12-15 00:49（Asia/Shanghai）在 `deploy/release` 运行 `python3 -m unittest -v test_node`，6 项通过。同一制品在两个状态目录得到不同的 `runtime.env`，配置文件不出现在活动版本目录里。Java 探针失败后正式单元回到上一份地址；下一份没有配置时清掉上一份变量。像密钥的值不出现在回执和状态目录的任何文件里。见[发布进程配置](../../../../docs/plans/20261215-发布进程配置.md)。决策笔记 30 篇通过，文档链接检查 231 篇通过。真实双环境进程没有跑。没有新的服务端接口，OpenAPI 未改。

2026-12-15 02:53（Asia/Shanghai）在 `deploy/release` 运行 `python3 -m unittest -v test_node`，8 项通过。消费者探针失败后 `consumer` 链接回到上一版，`active` 仍不存在；随后的 HTTP 发布只切换 `active`。本机仍是消费者时，HTTP 任务在下载前失败。同一次在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,OperationsTests,ProjectPermissionMatrixTests test`，31 项通过。静态包声明 `consumer` 时返回 `consumer_requires_jar`，发布表保持为空。Java 包冻结为 `consumer`，回滚沿用该投递方式并装回上一健康制品。见[后台消费者投递](../../../../docs/plans/20261215-后台消费者投递.md)。同一次 02:55（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp test`，1222 项，0 失败。`SourceSyncTests` 22 项错误仍是本机 Git `gpg.format=ssh` 被 JGit 拒绝。OpenAPI 20 份通过，决策笔记 31 篇通过，文档链接 260 篇通过。真实节点上的消费者交接没有跑。MySQL 集成测试未在本机跑，迁移只增加带默认值的非空列。

2026-12-15 03:08（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests test`，18 项通过。消费者健康之后，站点健康版本仍留在 `active`，消费者版本留在 `consumer` 字段。失败的下一笔消费者发布不改这两条。候选用 `inflightDelivery` 标明要切换的链接。一个节点仍是一行。见[活动版本按投递方式分列](../../../../docs/plans/20261215-活动版本按投递方式分列.md)。同一次核对里 OpenAPI 20 份通过，决策笔记 31 篇通过，文档链接 262 篇通过。03:10（Asia/Shanghai）全量 `sh ./mvnw -B -ntp test`：1223 项，0 失败。`SourceSyncTests` 22 项错误仍是本机 Git `gpg.format=ssh` 被 JGit 拒绝。真实进程没有对照。没有新的迁移。

2026-12-15 03:32（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseProvenanceTests,GitHubComparePathsTests,ProjectPermissionMatrixTests test`，14 项通过（溯源 8、路径比较 2、权限矩阵 4）。同一提交的站点和消费者都出现在反查里。路径对照写明这次发布和上一健康发布各自的链接；没有上一笔时不编造链接。见[发布落点按投递方式标明](../../../../docs/plans/20261215-发布落点按投递方式标明.md)。同一次核对里 OpenAPI 20 份通过，决策笔记 31 篇通过，文档链接 268 篇通过。03:33 全量 1226 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次标明无关，其余没有失败。没有新的迁移。真实 GitHub 比较没有跑。

2026-12-15 03:50（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests#productionPromotionStaysOnTheTestedLink,ReleaseServiceTests#receiptAndPromotionKeepSameObjectAndUndoCreatesNewGeneration,ReleaseServiceTests#consumerDeliveryStaysOnItsOwnSwitchAndStaticPackagesDoNotQueue test`，3 项通过。03:51 的全量 `sh ./mvnw -B -ntp test` 跑了 1231 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与提升改动无关，其余没有失败。`ReleaseServiceTests` 15 项通过。覆盖只在消费者上健康的制品不能提升为站点生产，只在站点上健康的制品不能提升为消费者生产，以及人工上传仍是空的 409。不满足时不增加生产代次。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 274 篇通过。真实双环境提升没有做。见[生产提升留在同一条链接](../../../../docs/plans/20261215-生产提升留在同一条链接.md)。

2026-12-15 03:57（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests test`，15 项通过。未声明链接的认领拿不到排队中的消费者发布，声明 `consumer` 后才把它领走。03:58 的全量 `sh ./mvnw -B -ntp test` 跑了 1231 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与认领过滤无关。同一轮在 `deploy/release` 运行 `python3 -m unittest -v test_node`，8 项通过。站点执行器的 `next` 查询带 `delivery=http`，消费者执行器带 `delivery=consumer`。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 276 篇通过。真实节点上两条执行器同时轮询没有做。见[认领按投递方式分开](../../../../docs/plans/20261215-认领按投递方式分开.md)。

2026-12-15 04:05（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests test`，16 项通过。消费者还在排队时，同一条链接上的第二笔被拒绝且不增加代次；站点的下一版可以创建。活动版本同时列出 `inflight` 和 `consumerInflight`。04:06 的全量 `sh ./mvnw -B -ntp test` 跑了 1232 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与未终态过滤无关。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 278 篇通过。真实节点上两条执行器同时切换没有做。见[未终态按链接分开](../../../../docs/plans/20261215-未终态按链接分开.md)。

从仓库根执行，使用专用中控、节点、候选 JAR 与目标架构 Agent，运行机备齐 Python 验收依赖。两个逻辑环境可共用一台物理开发机，记录验收时的真实拓扑。

```sh
python scripts/api-test/run-project-jobs-e2e.py --central CENTRAL_ALIAS --worker WORKER_ALIAS --jar PATH_TO_SERVER_JAR --agent PATH_TO_LINUX_AGENT --releases
```

2026-12-15 04:24（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ArtifactMergeGateTests,ReleaseServiceTests,ProjectPermissionMatrixTests test`。权限矩阵 4 项、发布 16 项通过。制品测试当时有 1 项因断言用的 `ObjectMapper` 没有注册时间模块而报错，与冻结逻辑无关。04:25 修正后 `sh ./mvnw -B -ntp -Dtest=ArtifactMergeGateTests test` 7 项通过：`jdk21` 与 `maven39` 按上报顺序留下，同一作业再上传仍是这两项；空数组不会被后来的 `jdk21` 回填；含空格的标签整份留空，架构仍记下。人工上传的 `sourceToolchains` 为空。04:26 全量 1235 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次冻结无关。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 284 篇通过。MySQL 集成测试未跑，V85 只增加可空列。真实构建节点没有跑。见[制品记下工具链](../../../../docs/plans/20261215-制品记下工具链.md)。

2026-12-15 04:43（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests,ProjectPermissionMatrixTests test`，发布 17 项、权限矩阵 4 项通过。没有授权时生产代次不增加，并返回 `authorization_missing`；换制品或换节点同样对不上。授权过期后新发布返回 `authorization_expired`。已经创建的发布在更晚的时钟上重放仍返回原代次。回滚不要求把上一版重新批一次。测试环境签发返回参数错误，不写入授权行。04:45 全量 1237 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与授权无关。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 288 篇通过。MySQL 集成测试未跑。真实双环境换包没有做。见[生产发布授权](../../../../docs/plans/20261215-生产发布授权.md)。

2026-12-15 04:52（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests#freshDependencyCheckIsRequiredBeforeTheNextGeneration,ProjectPermissionMatrixTests test`，新用例与权限矩阵 4 项通过。04:53 的 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests test` 18 项通过。别的服务的依赖不挡住这次发布。没有检查、拨测节点不在该环境时返回 `dependency_unverified`，最近一次失败返回 `dependency_unreachable`，都不增加代次。同一请求在后来的失败检查之后重放仍返回原发布。超过 24 小时的成功记录不再放行。回滚仍创建新代次。04:54 全量 1238 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次改动无关。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 290 篇通过。没有新增迁移。MySQL 集成测试未跑。真实端口没有拨。见[发布前要有拨通的依赖](../../../../docs/plans/20261215-发布前要有拨通的依赖.md)。

2026-12-15 05:01（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests#unclaimedReleaseIsCancelledAndTheSameRequestStaysCancelled,ReleaseServiceTests#staleApplyingSweepMarksUncertainWithoutLoginPrincipalAndNodeEvidenceStillWins test`，2 项通过。05:02 全量 `sh ./mvnw -B -ntp test` 跑了 1239 项，0 失败；`ReleaseServiceTests` 19 项通过。`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次扫描无关。未到 30 分钟的排队发布保持 queued。到时后该服务的排队发布变为 cancelled，证据写明没有下发；同一节点上已经认领的另一服务仍变为 uncertain。扫描不经过登录主体。同一 requestId 重放仍是已取消的那一行，换一个请求可以再排。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 292 篇通过。MySQL 集成测试未跑。节点离线现场没有做。见[无人认领的发布到时取消](../../../../docs/plans/20261215-无人认领的发布到时取消.md)和 `docs/logs/20261215-无人认领的发布到时取消.md`。

## 适用范围

`server/src/main/java/cloide/server/module/release/`、`server/src/main/resources/db/migration/V84__release_delivery.sql`、`server/src/main/resources/db/migration/V85__artifact_source_toolchains.sql`、`server/src/main/resources/db/migration/V86__release_authorizations.sql`、`GitHubApp.changedPaths`、`deploy/agent/publish-build.py`、`deploy/release/`、[生产提升留在同一条链接](../../../../docs/plans/20261215-生产提升留在同一条链接.md)、[生产发布授权](../../../../docs/plans/20261215-生产发布授权.md)、[发布前要有拨通的依赖](../../../../docs/plans/20261215-发布前要有拨通的依赖.md)、[无人认领的发布到时取消](../../../../docs/plans/20261215-无人认领的发布到时取消.md)、[认领按投递方式分开](../../../../docs/plans/20261215-认领按投递方式分开.md)、[未终态按链接分开](../../../../docs/plans/20261215-未终态按链接分开.md)、[制品记下工具链](../../../../docs/plans/20261215-制品记下工具链.md)和[节点构建制品协议](../../../../docs/protocol/node-jobs-v1.md)。
