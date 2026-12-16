# Agent 笔记：部署清单版本历史与确定性变更影响分析

状态：已实现

## 先说结论

部署清单影响报告由纯静态分析器比较两个已校验 JSON，再由项目服务补入当前健康发布；这样同一组输入永远得到同一顺序的结果，也不会在审查 PR 时执行构建、发布或读取密钥。开发者改清单比较规则时只改 `DeploymentManifestImpactAnalyzer`，查询版本或健康发布时只改 `DeploymentManifestService`，不要把 SQL、权限判断或凭据读取放进分析器。

## 问题

PR 审查不只关心文本差异，还要回答服务是否被删、依赖会波及谁、发布策略如何变，以及 `prod` 当前是否有实例受影响。若前端各自解析清单和后端数据，风险口径与传递依赖结果容易分叉；若分析时直接触发发布或读取配置值，只读审查就越过了权限和非密钥边界。

## 决策

- `DeploymentManifestImpactAnalyzer.compare` 只接收空基线或已确认的基线 JSON 与目标 JSON，输出服务差异、发布策略差异和下游影响。`DeploymentManifestService` 不负责字段级比较，而是负责 `ProjectAccess.requireRead`、候选清单复用 `DeploymentManifestValidator` 校验、按项目读版本，以及把活动发布交给 `assess` 计算最终风险。
- 服务输出按服务名排序，字段、依赖差、密钥引用名差、动作、原因码和检查项按字典序排序。活动发布按 `environment,service,delivery,serverId` 排序。`TreeSet`/`TreeMap` 或 SQL 的明确 `ORDER BY` 决定输出，不能使用散列表遍历结果充当接口顺序。
- 下游影响沿目标清单从服务指向依赖的有向边反推。`affectedBy` 只列直接变更的根服务，未直接修改但被波及的中间服务单独成为下游项。例如 `postgres.storage` 改变时，`orders-api` 与依赖它的 `orders-gateway` 都是下游，二者的 `affectedBy` 都是 `postgres`。
- 活动发布先过滤当前项目、受影响服务和 `healthy`，再按 `(environment,service,server_id,delivery)` 取 `generation` 最大项；`http` 与 `consumer` 不互相覆盖。直接变更命中生产当前健康发布提升为高风险，只有下游命中生产时至少为中风险；删除服务、服务类型改变或中间件存储改变无论是否有活动生产发布都为高风险。
- 空基线没有旧的发布策略可修改，因此仍返回目标顺序和策略，但对应 `*Changed` 为 `false`。新增中间件属于中风险；只有首次新增应用且没有其他中高风险条件时保持低风险。
- 明确版本始终带 `project_id` 查询，缺失与跨项目读取都返回同一资源不存在错误。分析接口是只读事务，不新增版本、不改变发布状态；报告只含引用名，不连接企业凭据系统。

### 正确做法

- 候选 PR 清单先通过项目服务校验，再把基线 JSON、目标 JSON 和已过滤的活动发布分别交给纯分析步骤；新风险条件在 `assess` 中统一决定，并用服务测试覆盖 SQL 与风险提升。
- 新增一种直接变更字段时，同时检查其动作、原因码、检查项和风险级别是否需要变化，保持接口枚举、OpenAPI 与测试一致。

### 不要这样做

- 不要把 `orders-gateway` 标成已修改，也不要把它依赖的中间下游 `orders-api` 当作直接变更根因；这会夸大变更面并丢失真正的触发服务。
- 不要只按服务取一条最新发布，否则 `consumer` 会遮蔽仍在线的 `http`，反之亦然；也不要为了生成风险报告查询服务配置值或密钥密文。
- 不要让 Controller 解释清单字段，或在分析接口中顺便保存 PR 候选版本；只有既有确认接口能够分配确认版本。

## 考虑过的备选方案

### 由前端读取两版清单后自行比较

这样能减少后端工作，但 Java 校验规则、前端解析和发布风险规则会出现多份事实源。项目隔离与活动发布关联仍需后端处理，因此把比较和最终风险统一放在后端。

### 为每次分析保存快照或新增依赖图展开表

持久化快照便于事后重放，却会引入写入时机、清理策略和迁移，而 PR 候选尚未确认。当前版本表和目标依赖图已经足以确定结果，所以不新增表、Flyway 脚本或 Maven 依赖。

### 复用发布状态机来计算分析风险

发布状态机负责暂停、生产授权、迁移窗口等执行门禁，它回答“现在能否发布”，不回答“清单差异影响谁”。本次只复用其当前健康发布语义，不把 PR 静态差异模仿成一次发布会绕过人工审查。

## 后果

- 收益是 PR 审查可以获得稳定、可测试的机器可读影响范围，前端只需呈现报告；接口不要求线上服务可用，也不会产生发布副作用。
- 代价是清单格式新增字段时必须显式加入比较规则，否则该字段不应默默参与风险判断。当前每次分析会读取相关历史清单并按受影响服务查询健康发布，后续只有在真实性能数据表明需要时再考虑缓存，缓存失效规则必须另做决策。

## 验证

在仓库根运行：

```powershell
cd server
.\mvnw.cmd -B -ntp "-Dtest=DeploymentManifestImpactTests,DeploymentManifestTests,ProjectPermissionMatrixTests" test
cd ..
node scripts/check-openapi.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

测试覆盖空基线、无变化、字段与发布策略变化、多跳下游、双投递链路的最高健康代次、生产直接与下游风险、双历史版本和权限/参数错误。

## 适用范围

- `server/src/main/java/cloide/server/module/project/service/DeploymentManifestImpactAnalyzer.java`
- `server/src/main/java/cloide/server/module/project/service/DeploymentManifestService.java`
- `server/src/main/java/cloide/server/module/project/service/DeploymentManifestValidator.java`
- `server/src/main/java/cloide/server/module/project/controller/DeploymentManifestController.java`
- `server/src/test/java/cloide/server/module/project/DeploymentManifestImpactTests.java`
- `docs/openapi/openapi-project.json`
