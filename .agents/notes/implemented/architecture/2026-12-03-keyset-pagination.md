# Agent 笔记：签收列表与模型用量明细的键集分页

状态：已实现

## 先说结论

`GET /api/projects/{projectId}/acceptance-records` 与 `GET .../coding-tasks/{taskId}/model-usage` 的调用明细改为键集（游标）分页。游标由 `cloide.server.common.KeysetCursor` 生成：不透明的 base64url 文本，内容为 `v1|时间|UUID`；解析失败、长度超过 128 或格式不对统一返回 40002，不回显内容。签收列表默认 20 条、最多 100 条，响应由数组改为 `{items, nextCursor}`（OpenAPI acceptance 2.0.0）。模型用量 `calls` 默认 100 条、最多 500 条，新增 `nextCursor`；`budget` 与 `cost` 仍是整个任务的合计（OpenAPI gateway 0.3.0）。不新增 Flyway。

## 问题

签收列表原本固定 `LIMIT 100`，超过 100 条就看不到更早的记录；模型用量把一个任务的全部调用一次返回，长任务的响应无上限。两者都是只追加、按时间排序的账本。

## 决策

- 用键集分页而不是偏移量：翻页期间新增行不会让后续页重复或漏行，深翻页也不需要扫描被跳过的行。
- 排序键带主键做决胜，且两列方向一致：签收按 `created_at DESC, id DESC`，调用按 `started_at ASC, call_id ASC`。游标记最后一行的两个值，下一页条件为严格的“之后”，写成 `created_at <= ? AND (created_at < ? OR id < ?)`（调用侧方向相反）。冗余的前一项让条件落在索引范围上。
- 时间从结果集按 `LocalDateTime` 读、再按 `LocalDateTime` 绑定，不经过 JVM 或连接时区换算，`DATETIME(6)` 的微秒保留在游标里。
- 现有索引已覆盖：`idx_project_acceptance_records_project (project_id, created_at)`、`idx_project_model_calls_task (project_id, task_id, started_at)`，InnoDB 二级索引隐含主键。签收列表正向扫描得到 `created_at, id` 升序，反向扫描得到两列都降序。所以决胜键必须与时间同向；`DESC, id ASC` 混排做不到免排序（初版就是这样写的，GLM 审查指出后改正）。

### 正确做法

- 新的只追加账本列表沿用 `KeysetCursor`，排序键必须唯一（时间 + 主键）。
- 合计值单独计算，不要从当前页累加。

- 排序的两列保持同一方向，否则索引无法免排序。

### 不要这样做

- 不要把游标内容当作接口契约暴露给前端解析；只原样回传。
- 不要用 `OFFSET` 给账本分页。

## 考虑过的备选方案

### 沿用 `PageResult`（page / page_size / total）

管理后台用户列表在用。但 `total` 需要额外 `COUNT`，偏移量在追加写入时会错位，签收与调用账本都更适合游标。

### 签收列表保持数组、用响应头返回游标

不破坏响应形状，但仓库其他游标接口（`RefPage`）都放在响应体里，且仓库内没有该接口的调用方（已检索 `web/`、`android/`）。选择与 `RefPage` 一致的 `{items, nextCursor}`，并把 OpenAPI 主版本升到 2.0.0 标明不兼容。

## 后果

- 收益：两个列表的响应大小有上界，翻页结果稳定。
- 代价：签收列表响应形状变化（无现有调用方）。模型用量默认只返回前 100 条调用，调用方需用 `nextCursor` 取后续页；仓库内唯一调用方 `scripts/eval/run-ai-coding-eval.py` 只读 `budget`，不受影响。

## 验证

- `KeysetCursorTests`（往返、空游标、篡改/超长/版本不对）、`AcceptanceServiceTests.listPagesNewestFirstWithAStableCursor`、`ModelGatewayTests.usageCallsArePagedButTotalsCoverTheWholeTask`；`AcceptanceMySqlValidationIT.listKeysetPagingUsesMicrosecondCreatedAtOnMySql` 在隔离 MySQL 上验证微秒游标。
- 日志：[开发日志](../../../../docs/logs/20261203-签收列表与用量明细分页.md)。

## 适用范围

- `server/src/main/java/cloide/server/common/KeysetCursor.java`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceService.java`、`AcceptanceController.java`
- `server/src/main/java/cloide/server/module/gateway/ModelGatewayService.java`、`ModelUsageController.java`
- `docs/openapi/openapi-acceptance.json`、`docs/openapi/openapi-gateway.json`
