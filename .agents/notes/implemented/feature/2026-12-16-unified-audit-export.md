# Agent 笔记：企业统一审计检索与导出

状态：已实现

## 先说结论

平台管理员现在通过 `GET /api/admin/audit-events` 与 `GET /api/admin/audit-events/export` 跨模块读取九张既有审计表，不再依赖各模块的单对象接口。服务不写任何表、不新增迁移，只选择非敏感列；检索用逐表有界查询加 Java 确定性归并，按 `(occurredAt DESC, category DESC, eventId DESC)` 排序并用同微秒 tie-break 游标翻页，导出支持 `ndjson`、`json`、`csv`。任何新审计分类或敏感字段都必须先在 `AdminAuditService.Category` 里显式登记非敏感列、摘要规则和权限边界，不能把原表整行塞进响应。

## 问题

企业稳定版已经将成员授权、Agent Token、模型网关密钥、GitHub App 凭据、数据库凭据、主密钥重加密、中控实例清理、生产发布授权和需求签收分别写入九张表。平台管理员在合规核查时需要一个统一入口，能按操作者、项目、节点、分类和时间窗口检索并按稳定顺序翻页，还要能导出可审计文件。难点有两个：九张表的时间列、tie-break 类型和敏感列各不相同；同微秒记录跨表出现时，普通 offset 分页会漏行或重复。另一个硬边界是任何响应和导出都不能出现明文凭据、密钥、Token、摘要、密文或签收正文。

## 决策

- 只在 `AdminAuditService` 内维护一张显式的九分类清单。每个分类声明表名、时间表达式（`acceptance` 用 `COALESCE(signed_at, created_at)`）、tie 列（`project_member` 与 `model_gateway_key` 用数值 `id`，其余七张用 UUID 列）、操作者表达式（`acceptance` 用 `COALESCE(signed_by, created_by)`）、`project_id`/`server_id` 是否存在、允许查询的列与摘要拼接规则。新增分类时必须同时补测试与 OpenAPI，而不是复制查询逻辑。
- 列表查询禁止使用 `SELECT *`，每张表只查映射所需的白名单列。`project_member.detail` 只在替换换行并截断后附加到摘要；`project_model_gateway_key_rotations.api_key_sha256`、`project_acceptance_records.evidence_json`/`requirement_detail`/`sign_comment`/`manual_interventions` 从 SQL 选择列表中直接排除，因此即使数据库里存在敏感内容，也不会进入内存响应模型。
- 不写九路 `UNION ALL`。先按选中分类对每张表做 `WHERE ... ORDER BY time DESC, tie DESC LIMIT (limit + 1)` 的有界查询，再在 Java 中按时间戳（实际 `Instant` 微秒值，不按字符串比较）、分类倒序、eventId 倒序归并，取前 `limit` 条；合并条数大于 `limit` 时 `hasMore=true`，以第 `limit` 条生成下一页游标。这样 H2（MySQL 模式）与 MySQL 8.4 使用同一套 SQL 形态，也避免多表 UNION 的排序/参数方言差异。
- 游标为 Base64URL 无填充编码的 `<epochMicros>|<category>|<eventId>`。下推规则由全局倒序推出：对分类大于游标分类的表只查 `time < cursorTime`；同分类查 `time < cursorTime OR (time = cursorTime AND tie < cursorTie)`；分类小于游标的表查 `time <= cursorTime`。数值型分类把 `pm-`/`mg-` 标识解析回 `long id`，其余七类按 UUID 字符串比较。非法 Base64、段数不对、未知分类或 eventId 形状不符一律返回 40002。
- 过滤规则是白名单交集：`projectId` 只保留有 `project_id` 的四类（`project_member`、`model_gateway_key`、`release_authorization`、`acceptance`），`serverId` 只保留有 `server_id` 的两类（`agent_token`、`release_authorization`）；跳过后的实际参与分类按字典序写回 `AuditPage.categories`。`from`/`to` 解析为 `OffsetDateTime` 或 `Instant`，按 UTC 微秒闭区间比较；`from > to` 返回 40002。
- `AdminAuditService.search` 与 `AdminAuditService.export` 第一行都调用 `access.requireAdmin()`，保证未登录 401、非管理员 403 先于任何参数解析。检索 `limit` 默认 50、范围 `[1, 200]`；导出默认 500、范围 `[1, 2000]`。导出 `ndjson` 每行一个事件 JSON 并以 `\n` 结尾，`json` 返回单个对象，`csv` 固定表头并先对 `=`、`+`、`-`、`@`、`\t`、`\r` 起始的单元格前置 `'`，再把 `\r`/`\n` 换成空格并按 RFC 4180 包裹/双写引号。

### 正确做法

- 新增审计分类时，在 `AdminAuditService.Category` 声明表、时间表达式、tie 列、操作者列、可过滤维度、选择列和 `mapRow` 分支，并在 `AdminAuditTests` 加聚合、同微秒游标和敏感字段断言。
- 导出响应头由 Controller 统一设置 `Content-Disposition`、`Cache-Control: no-store`、`X-Audit-Export-Count`、`X-Audit-Export-Truncated`，媒体类型通过 `ResponseEntity.contentType(...)` 设置，保持 `@GetMapping` 简洁格式以匹配 `scripts/check-openapi.mjs` 的路径识别。

### 不要这样做

- 不要把 `SELECT *` 或整行 JSON 映射进 `AuditEvent`。例如把 `project_model_gateway_key_rotations.api_key_sha256` 或 `project_acceptance_records.evidence_json` 选出来再靠 DTO 丢弃，会让敏感值进入内存、日志或序列化路径，违反导出边界。
- 不要用 `(time, category, eventId)` 以外的 offset/页码分页，也不要按 `occurredAt` 字符串字典序排序：`Instant.toString()` 省略零微秒，字符串比较会让 `.000001Z` 与 `Z` 顺序颠倒；同微秒跨表重复行也会被 offset 分页漏掉。

## 考虑过的备选方案

### 九路 `UNION ALL` 后统一排序分页

看起来 SQL 更集中，但九张表的列名、类型、时间表达式和 tie 列不同，需要在每个分支里补空列和统一时间格式；`LIMIT/OFFSET` 在 H2 与 MySQL 的微秒处理及排序稳定性上也需要额外验证。逐表有界查询加 Java 归并只对每表取 `limit+1` 行，行为可逐分类测试，且新增分类不改变 UNION 列对齐。

### 为统一审计新建一张物化审计表或视图

物化表需要新增迁移和写路径双写，九张既有表的写入事务都要改造，并带来双写一致性、回填和保留策略成本；本专题明确只读复用九张表。数据库视图则仍受 H2/MySQL 方言、权限和列白名单维护困扰。

### 让导出直接复用检索接口的 JSON 包装或客户端拼接

合规导出需要固定内容类型、附件文件名、导出计数/截断头和 CSV 公式注入防护；交给客户端拼接会丢失跨表一致性、公式防护和响应头契约。服务端在同一个查询结果上生成三种格式更能保证 `count`/`truncated`/`categories` 语义一致。

### 对 CSV 只做 RFC 4180 引号转义，不做公式防护

RFC 4180 解决逗号、引号和换行，不解决以 `=`、`+`、`-`、`@`、`\t`、`\r` 开头单元格在电子表格中的公式执行；目标标识等字段可能来自外部制品编号或实例 ID，必须先行前置单引号。

## 后果

- 收益：九张审计表有统一只读出口，管理员可以组合过滤、确定性游标翻页和合规导出；敏感列从 SQL 层就不读取，CSV 单元格具备公式注入防护。
- 代价：每页会对选中的每张表各做一次有界查询（最多九次），跨表结果在内存中归并；导出最多取 `limit + 1`/表（默认 500，上限 2000），不是流式导出。审计表继续各自的既有写入路径，不因本接口增加统一写入语义。
- 代价与边界：当前九个分类和固定摘要格式由服务内枚举白名单维护；新增审计表或需要新的摘要字段时必须同时更新服务、OpenAPI 与测试。`project_member.detail` 只做去换行与 255 字符截断，不负责识别业务正文中的任意敏感文本，写入方仍须保证该列本身不含密钥。

## 验证

在 `server/` 运行：

```sh
cd server && ./mvnw -B -ntp test -Dtest=AdminAuditTests,RecoveryLedgerTests,ClusterInstanceRegistryTests,CredentialKeyRotationTests -DargLine="-Djdk.attach.allowAttachSelf=true"
```

覆盖 401/403、九表聚合与 `(occurredAt DESC, category DESC, eventId DESC)` 顺序、分类/操作者/项目/节点/时间闭区间及非法参数 400、同微秒跨表与同表游标分页零重复零漏行、联合非法游标、`ndjson`/`json`/`csv` 格式与响应头、CSV 公式注入与敏感字段不泄漏。隔离 MySQL 8.4 用例由 `AdminAuditMySqlValidationIT` 在 `RUN_MYSQL_VALIDATION_TESTS=true` 时执行。

契约与文档检查：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

## 适用范围

- `server/src/main/java/cloide/server/module/system/AdminAuditService.java`
- `server/src/main/java/cloide/server/module/system/AdminAuditController.java`
- `server/src/test/java/cloide/server/module/system/AdminAuditTests.java`
- `server/src/test/java/cloide/server/module/system/AdminAuditMySqlValidationIT.java`
- `docs/openapi/openapi-system.json`
- `docs/plans/20261216-企业统一审计检索与导出.md`
- `docs/logs/20261216-企业统一审计检索与导出.md`
