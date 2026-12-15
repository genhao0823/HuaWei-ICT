# Agent 笔记：把节点中间件备份恢复接到中控

状态：已实现

## 先说结论

节点上已有 PostgreSQL、Redis、RabbitMQ 的备份与恢复工具，但以前只能在机器上手工执行。现在项目成员通过中控 API 登记实例并发起作业，成功后分别读到「备份已生成」和「已恢复并核验」。作业走独立于 `job.execute` v1 的 `middleware.*` 协议；同一作业的丢失回执只对账，不再第二次调用工具。恢复作业可以指向触发时已经冻结的项目告警，告警详情列出这次恢复的状态和核验结论。升级前检查只在最近一次成功备份带有受支持镜像、同一归档已经成功恢复到新目录、并且没有未结束作业时才记下。它不启动升级。项目拓扑在发布行之后列出已登记实例，镜像取最近一次成功备份。只有磁盘告警会点名同一节点上的这些实例。依赖的 TCP 检查先拨这个服务最近一次站点发布所在的节点，后健康的消费者不把这次拨测拿走。服务记下依赖之后，新发布要有 24 小时内由仍分配在该环境的节点拨通的检查，否则不增加代次；回滚不看这次检查。本轮没有对真实中间件实例做演练，不能把单元测试当成真实验收。

## 问题

备份工具如果只在节点本地使用，中控无法对账、也无法在项目授权下阻止越权操作。把备份塞进仓库测试作业会扩大 `job.execute` 信封，并让旧 Agent 在清单里遇到未知字段而无法启动。恢复若覆盖源实例，一次失败会同时毁掉原始数据。宣布“已核验”却不检查证据形状，会把“脚本退出码为 0”误当成业务数据已按恢复点边界回来。

## 决策

中控只登记实例引用和可对账作业，真正执行仍调用 `deploy/middleware/instance.py` 与 `postgres_pitr.py`。恢复目标必须是新的空目录。节点先发送 `middleware.ready`，并在能力中声明 `middleware.ops.v1`，中控才派发。未声明该能力时返回 `MIDDLEWARE_CAPABILITY_MISSING`（40914），给未合并的快照基线预留 40910–40913。清单新增可选 `middleware` 字段，必须先升级能识别该字段的 Agent 再改清单。

恢复请求可以带上 `alertId`。告警必须属于本项目，并且 `server_id` 与实例节点相同；否则分别是 404 和 409。备份不能带告警编号。告警详情的 `recoveries` 只列出关联作业的状态、发起人和核验结论（成功恢复为 `restored_verified`），完整证据仍在中间件作业上。V66 增加可空 `alert_id`，不回填历史作业。

成功备份的证据至少包含 `sha256` 与 `bytes`。节点可以把备份清单里的 `image` 作为 `productImage` 一并交上。没有这一项的旧回执仍然成功。带了就必须是该类型目前的默认镜像，或同一官方仓库的 `名称@sha256:` 摘要。PostgreSQL 是 `postgres:18.6-alpine3.23`，两种 Redis 是 `redis:8.10.3-alpine`，RabbitMQ 是 `rabbitmq:4.3.7-management`。

升级检查看的是这个实例最近一次成功备份。镜像不受支持、同归档没有成功的新实例恢复，或者还有排队或已接单的作业，都不记下。同一组备份和恢复再次调用返回原记录。剩余磁盘不在中控这条记录里。

已登记实例出现在项目拓扑里，跟在原有发布行后面。`role` 为 `middleware`，`service` 是类型，`productImage` 只取该实例编号最大的一次成功备份。没有备份、证据不是对象、或镜像不是短文本时，这一项为空。另一个项目的实例不会出现。节点没有分配到该项目时也不出现。

同一环境下，已经有发布目标的服务可以记下依赖哪一个实例。实例所在节点必须也分配在这个环境。测试上的服务不能指向只放在开发或生产节点上的库。同一条边再记一次返回原记录。去掉之后列表里不再出现。这只说明谁依赖谁，不说明端口通了，也不说明目录还剩多少空间。

磁盘告警的详情列出同一项目、同一节点上的实例。CPU 和其他指标给出空列表。这里点名的是整机磁盘告警，不是某个实例目录还剩多少字节。成功恢复时，PostgreSQL 要能说明源库订单、目标订单以及源库仍可写入；PITR 还要包含恢复点名称、实际重放位置，以及点后被排除的订单。Redis 持久型核对键和剩余 TTL，缓存型只记录空缓存并以应用为准。RabbitMQ 分开给出拓扑核对和业务消息 ID。证据不合格时中控拒绝写入成功终态。

### 正确做法

- 调用 `/api/projects/{projectId}/middleware/operations` 发起备份或恢复，用同一 `requestId` 重放以取得原作业。
- 在作业清单中登记允许操作的实例路径，由节点执行器拒绝未登记路径。

### 不要这样做

- 不要把中间件路径或工具参数放进 `job.execute`。
- 不要对源实例做原地恢复，也不要在没有真实实例时把夹具结果写成演练通过。
- 不要把其他节点的告警接到这次恢复上，也不要把备份作业写成告警的恢复记录。
- 不要在没有受支持镜像和同归档的成功恢复时记下升级检查，也不要把它当成升级已经开始。
- 不要让调用方另填一个版本。镜像只来自节点备份清单。
- 不要把 CPU 或内存告警写成中间件容量告警，也不要在拓扑里编造还没备份过的镜像。
- 不要把依赖记录写成连接已经测通，也不要让测试环境的服务指向另一个环境的实例。
- 不要让调用方填剩余字节。数字只来自节点已经上报的挂载点，并且只取盖住实例目录的最长挂载点。
- 不要让调用方填监听地址或“已经连通”。地址来自实例目录的 compose.json，是否接通只由发布节点的拨测回报。
- 不要在没有依赖时也拦住发布，也不要要求拨测节点等于这次发布的目标节点。回滚不因为检查过期而停住。

## 考虑过的备选方案

让调用方在登记实例时声明版本。那样中控记下的是人填的字符串，不是节点备份时看到的镜像。所以版本只从成功备份的清单进来，升级检查再核对它是不是这条产品线认的镜像。

### 为中间件另开一个拓扑接口

可以不改现有发布行。运维已经从项目拓扑看节点上有什么，另开接口会让中间件继续缺席。所以中间件行接在原有发布行后面，用 `role` 区分。

### 让调用方声明连接已经测通

可以在依赖上加一个 reachable。那是人填的，也分不清是哪台机器拨的。所以地址从节点备份时读到的实例清单冻结，再派给这个服务最近一次站点发布所在的节点去拨。后健康的消费者若代次更大，按全服务代次去拨会把检查从仍在跑站点的机器上拿走。因此先取非 `consumer` 里代次最大的那次；只有消费者发布时才拨消费者那台。同一条链接里不要求这次发布已经健康。拨不通就记失败原因，没有回报就空着。

### 让调用方填实例目录剩余字节

可以在登记实例时加一个数字。那是人填的，过一会儿就过期，也分不清它属于哪一次上报。所以只读节点新鲜窗口里的挂载点快照，没有快照就空着。

### 允许跨环境依赖

测试上的订单服务有时会临时连生产库。那样一条记录分不清流量该留在哪个环境，也让误连生产库变得合法。所以依赖的服务和实例节点必须在同一个环境。

### 复用 job.execute

可以少一条协议，但会修改已冻结的作业信封，并迫使所有节点同时升级。因此单独增加 `middleware.*`。

### 一开始继续用 V54，合并前再改号

preview 当时止于 V53，本分支最初从 V54 追加。随后为与未合并的 A3（V54–V56）并行合入，用新提交把尚未执行的脚本调整为 V57，而不是改写历史或修改已执行脚本。

## 后果

- 项目成员可以在授权范围内对账备份和恢复，丢回执不会重复执行。
- 节点必须先升级再写入 `middleware` 配置；未升级节点不会被派发。
- 升级检查只记下一组已核验的备份和恢复，不启动升级，也不代替节点上的剩余磁盘检查。
- 拓扑和磁盘告警只引用已经登记的实例。剩余字节来自该节点约 90 秒内的挂载点上报，是文件系统剩余空间，不是目录内文件合计。没有上报时为空。TCP 是否接通由站点发布所在节点拨备份回执里的监听地址。只有消费者发布时才改由消费者那台去拨。应用账号是否能登录，仍然要在节点上核对。
- 服务依赖只约束同一环境。记下依赖之后，新发布要有 24 小时内拨通的检查，否则不增加代次。回滚不看这次检查。没有依赖的服务不受影响。
- 真实 Docker 中间件演练（`pitr_smoke.py` / `smoke.py`）仍是待验证项。
- 迁移当时为 V57，可与未合并 A3 的 V54–V56 并行合入 preview；A4 从 V58 起。2026-12-14 恢复作业另加可空 `alert_id`（V66），不改 V57。

## 验证

- 中控：`sh ./mvnw -Dtest=MiddlewarePostgresTests,MiddlewareRedisRabbitTests,OperationsTests test`
- 节点：`go test ./internal/middleware ./internal/jobs ./cmd/cloide-agent`
- 契约与文档：`node scripts/check-openapi.mjs`、`node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`、`node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`
- 计划与协议：[B2 计划](../../../../docs/plans/20261201-B2中间件备份恢复接入中控.md)、[升级前检查](../../../../docs/plans/20261215-中间件升级前检查.md)、[拓扑与磁盘告警](../../../../docs/plans/20261215-中间件拓扑与磁盘告警.md)、[服务依赖](../../../../docs/plans/20261215-服务对中间件的依赖.md)、[实例目录剩余容量](../../../../docs/plans/20261215-实例目录剩余容量.md)、[连接检查](../../../../docs/plans/20261215-依赖的连接检查.md)、[留在站点节点](../../../../docs/plans/20261215-连接检查留在站点节点.md)、[发布前要有拨通的依赖](../../../../docs/plans/20261215-发布前要有拨通的依赖.md)、[middleware-ops-v1](../../../../docs/protocol/middleware-ops-v1.md)
- 恢复证据原则仍见[有状态服务的恢复证据](2026-11-12-stateful-recovery-evidence.md)
2026-12-14 在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=MiddlewarePostgresTests,MiddlewareRedisRabbitTests,OperationsTests test`。`MiddlewarePostgresTests` 6 项、`MiddlewareRedisRabbitTests` 3 项通过；修正夹具后 `OperationsTests` 3 项通过，时间 2026-12-14 16:08（Asia/Shanghai）。覆盖同一节点告警可关联、跨项目 404、跨节点 409、备份不能带告警，以及告警详情只列出关联恢复。同日 OpenAPI 20 份、决策笔记 30 篇、文档链接 193 篇通过。见[告警与恢复计划](../../../../docs/plans/20261214-告警与恢复作业.md)。隔离 MySQL 上的 V66 列类型没有在本机跑，CI 的 Verify Server 会跑 `MiddlewareMySqlValidationIT`。真实中间件演练没有做。

2026-12-15 01:16（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=MiddlewarePostgresTests,MiddlewareRedisRabbitTests test`，12 项通过。同日 01:17 的全量 `sh ./mvnw -B -ntp test` 跑了 1209 项，其中 `SourceSyncTests` 22 项在 `start` 里因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次中间件改动无关；其余没有失败。节点 `GOTOOLCHAIN=go1.26.11 go test ./internal/middleware/ ./internal/jobs/ ./cmd/cloide-agent/` 通过。同日 OpenAPI 20 份、决策笔记 30 篇、文档链接 237 篇通过。隔离 MySQL 上的 V77 没有在本机跑。

2026-12-15 01:24（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests test`，4 项通过。01:26 的全量 `sh ./mvnw -B -ntp test` 跑了 1210 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与拓扑改动无关，其余没有失败。覆盖三种已登记实例出现在发布行之后、镜像取最近一次成功备份、磁盘告警只点名同节点实例、CPU 告警列表为空，以及另一项目的成员读不到这份拓扑。没有新增迁移。同日 OpenAPI 20 份、决策笔记 30 篇、文档链接 239 篇通过。实例目录剩余容量和连接检查没有做。

2026-12-15 01:31（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests test`，5 项通过。01:32 的全量跑了 1211 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与依赖记录无关，其余没有失败。覆盖同一环境才能记下、跨环境 409、别的项目实例 404、再记一次返回原记录、只读成员不能改、去掉后列表为空。同日 OpenAPI 20 份（运维 7 个端点）、决策笔记 30 篇、文档链接 241 篇通过。隔离 MySQL 上的 V78 没有在本机跑。连接检查没有做。

2026-12-15 01:38（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests test`，6 项通过。01:39 的全量跑了 1212 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与挂载点读取无关，其余没有失败。覆盖最长挂载点、`/srv` 不盖住 `/srv2`、发布行为空、磁盘告警带上同一数字、CPU 告警不列中间件。没有新增迁移。同日 OpenAPI 20 份、决策笔记 30 篇、文档链接 243 篇通过。没有对真实磁盘做 `df`。连接检查没有做。

2026-12-15 01:49（Asia/Shanghai）在 `agent/` 运行 `GOTOOLCHAIN=go1.26.11 go test ./internal/link/ ./internal/middleware/ ./internal/jobs/ ./cmd/cloide-agent/`，通过。01:50 在 `server/` 运行连接检查这一项，通过。01:52 的全量跑了 1213 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与拨测无关，其余没有失败。覆盖检查派到发布节点、地址来自备份回执、失败不能改成成功、没有监听地址时拒绝、只读成员不能发起。同日 OpenAPI 20 份（运维 9 个端点）、决策笔记 30 篇、文档链接 245 篇通过。隔离 MySQL 上的 V79 没有在本机跑。没有对真实中间件拨端口。应用级认证没有做。

2026-12-15 03:37（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=OperationsTests#consumerReleaseLeavesTheHttpNodeOnTheConnectionCheck,OperationsTests#releaseNodeDialsTheListenAddressReportedByTheBackup test`，2 项通过。03:38 的全量 `sh ./mvnw -B -ntp test` 跑了 1227 项；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与拨测派发无关，其余没有失败。`OperationsTests` 16 项通过。覆盖后健康的消费者不把拨测从站点节点拿走，以及只有消费者发布时才拨消费者那台。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 270 篇通过。没有对真实中间件拨端口。应用级认证没有做。

2026-12-15 04:53（Asia/Shanghai）在 `server/` 运行 `sh ./mvnw -B -ntp -Dtest=ReleaseServiceTests test`，18 项通过。04:54 全量 1238 项，0 失败；`SourceSyncTests` 22 项仍因本机 Git 配置 `gpg.format=ssh` 被 JGit 拒绝，与这次改动无关。已记下依赖但没有 24 小时内拨通记录时，新发布不增加代次。没有新增迁移。同日 OpenAPI 20 份、决策笔记 31 篇、文档链接 290 篇通过。真实端口没有拨。见[发布前要有拨通的依赖](../../../../docs/plans/20261215-发布前要有拨通的依赖.md)。

- V57 隔离 MySQL IT：`MiddlewareMySqlValidationIT`（2026-12-03，见 [V57/V58 IT 日志](../../../../docs/logs/20261203-V57V58隔离MySQL集成测试.md)）。`MiddlewareStore` 读取时间原先用 `getTimestamp().toLocalDateTime()`，按 JVM 默认时区还原，要求 JVM 时区与 `DB_TIMEZONE` 一致。2026-12-12 起改为 `getObject(列, LocalDateTime.class)` 按字面量读，不再依赖任何时区，见[数据库会话时区固定为 UTC](2026-12-12-database-session-time-zone-utc.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/middleware/`
- `server/src/main/resources/db/migration/V57__middleware_operations.sql`
- `server/src/main/resources/db/migration/V66__middleware_operation_alert.sql`
- `server/src/main/resources/db/migration/V77__middleware_upgrade_checks.sql`
- `server/src/main/resources/db/migration/V78__project_service_dependencies.sql`
- `server/src/main/resources/db/migration/V79__project_connection_checks.sql`
- `agent/internal/middleware/`
- `server/src/main/java/cloide/server/module/operations/ConnectionCheckService.java`
- `docs/openapi/openapi-middleware.json`
- `docs/openapi/openapi-operations.json`
- `docs/protocol/middleware-ops-v1.md`
- [发布前要有拨通的依赖](../../../../docs/plans/20261215-发布前要有拨通的依赖.md)
