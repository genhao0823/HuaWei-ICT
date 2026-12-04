# Agent 笔记：网关实测用量与按量单价进入签收证据

状态：已实现

## 先说结论

项目网关可以配置每百万 token 单价与币种，单价在租约签发时冻结。任务用量接口和 A5 签收证据都通过 `ModelUsageLedger` 读取同一份调用账本，按租约冻结单价算费用；只有全部计量 token 都有单价且币种唯一时才给金额。签收证据新增 `measuredUsage`，实测能覆盖的申报缺口不再列出，申报与实测不符或实测无单价时列为非阻塞缺口。Flyway **V62**。

## 问题

A5 只能记录登记人申报的模型、token 和费用，B1 账本里的实际值没人用。只记 token 也算不出费用；若按"当前策略单价 × 历史用量"计算，任务中途改价会让已发生的调用被追溯重算。签收账本和任务用量接口各算一遍又容易口径不一致。

## 决策

单价放在项目策略上（三项同时给出或同时省略），签发租约时复制到租约行。费用按租约分组求和，因此改价只影响之后签发或轮换出的租约。金额用 `DECIMAL`，保留 6 位小数 HALF_UP；不换汇，多币种只报 `mixed_currency`。

`ModelUsageLedger` 是唯一计算入口，任务用量 API 的 `cost` 与签收证据的 `measuredUsage.cost` 同源。签收时实测值随证据冻结。新增缺口 `measured_cost_unpriced`、`declared_usage_mismatch` 只提示；`declared_model_missing`、`declared_cost_missing` 在实测已覆盖时不再列出。阻塞缺口集合不变。

### 正确做法

- 需要按量核对时，先在网关策略写入单价，再派发编码任务。
- 签收人以 `measuredUsage` 为准核对申报值，偏差写进签收意见。

### 不要这样做

- 不要用当前策略单价回算历史调用；单价以租约冻结值为准。
- 不要在两处分别写费用 SQL；统一走 `ModelUsageLedger`。
- 不要把 `declared_usage_mismatch` 加进阻塞缺口：未走网关的历史任务、或企业另有计价依据时，申报值仍可能合理不同。
- 不要修改 V61 或更早脚本；单价只由 V62 追加。

## 考虑过的备选方案

### 备选方案一：在每条调用记录上冻结单价

粒度更细，但单价随租约冻结已足够：同一租约内模型与策略版本不变。调用行加三列只会放大账本。

### 备选方案二：签收时把实测值覆盖写进 declared 列

能复用现有列，但会混淆"申报"与"实测"两种来源，也破坏 A5"中控不核实申报值"的约定。因此实测值只进证据 JSON。

## 后果

- 收益：签收人能看到中控记账的 token 与费用，并自动发现申报偏差；任务中途改价不追溯。
- 代价：未走网关或未定价的任务仍只能依赖申报值；不支持换汇和阶梯价。
- 需要重新评估的触发条件：企业要求缓存命中折扣、阶梯价或统一换汇时，再引入计价规则表。

## 验证

- `cd server && sh ./mvnw -B -ntp -Dtest='ModelGatewayTests,AcceptanceServiceTests,ProjectPermissionMatrixTests' test`
- 隔离 MySQL：`ModelGatewayMySqlValidationIT#v62PricingColumnsAndCostRollupUseMysqlDecimal`（`RUN_MYSQL_VALIDATION_TESTS=true`）
- `node scripts/check-openapi.mjs`
- [开发计划](../../../../docs/plans/20261203-B1实测用量写回A5账本与按量单价.md)、[开发日志](../../../../docs/logs/20261203-B1实测用量写回A5账本与按量单价.md)
- 前置决策：[模型网关](2026-12-01-coding-model-gateway.md)、[签收账本](2026-12-01-enterprise-acceptance-ledger.md)

## 适用范围

- `server/src/main/java/cloide/server/module/gateway/ModelUsageLedger.java`
- `server/src/main/java/cloide/server/module/gateway/ModelGatewayService.java`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceService.java`
- `server/src/main/resources/db/migration/V62__model_gateway_pricing.sql`
- `docs/openapi/openapi-gateway.json`、`docs/openapi/openapi-acceptance.json`
