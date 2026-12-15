# Agent 笔记：发布回滚链路验证

状态：已实现

## 先说结论

已用真实 MySQL 上的 `ReleaseService`/`ArtifactService` 序列验证好版本 → 坏版本 → 显式回滚：v1 健康、v2 健康、回滚生成新代次并切回 v1 字节；坏版失败不替换活动版本且失败版不可回滚；后台消费者链接与站点链接互不影响。Linux 上执行器测试新增显式回滚用例并全部 9 项通过。

## 问题

M3A 仍保留“完成好版本 → 坏版本 → 回滚的实测，核对用户请求、后台消费者和业务数据”未勾选；此前虽然 H2 单测和真实环境人工验收已有记录，但缺少在隔离 MySQL 上由真实表/服务执行的发布回滚序列自动化验证，也缺少执行器对显式回滚代次的自动回归。

## 决策

- 新增 `ReleaseRollbackMySqlValidationIT`，在隔离 MySQL 8.4 上使用真实 `JdbcTemplate`/`ArtifactService`（临时文件制品目录）/`ReleaseService`，只 mock 外部 `ProjectRunService` 与 `ProjectAccess`，用 `TransactionTemplate` 显式提交各状态流转。
- 验证节点在 applying 阶段可以读取正确制品字节（`downloadForNode` 仅允许 applying），健康版本保持摘要；显式回滚新代次强制使用上一健康制品字节和 action=rollback；失败版本不改变 `nodeVersions` 的活动链接，失败版本 rollback 被拒绝。
- 后台消费者使用 Java 包 consumer 链接：v1 健康、v2 失败后 consumer 链接保持 v1，同时站点活动链接仍是 orders 的回滚版；保证两条链接独立。
- 在 `deploy/release/test_node.py` 增加真实签名静态归档的坏版本失败恢复 + 显式回滚回归，Linux 临时目录运行全部 9 项。
- 本任务只补验证与文档，不改生产发布/回滚逻辑（既有行为已满足序列）；真实 systemd/业务请求与订单数据演练仍是后续环境验收。

## 考虑过的备选方案

- 只在 H2 单测中加断言：已有类似覆盖，缺少 MySQL 方言/真实表序列验证；新增隔离 MySQL IT。
- 启动真实 Java 订单服务/systemd 单元做回滚演练：需要完整宿主环境与真实流量，当前 Linux 容器环境和权限不具备；留给企业环境验收，并用隔离 MySQL + 执行器测试覆盖中控与执行器逻辑。
- 让 `downloadForNode` 允许 healthy 状态下载：节点下载语义只针对 applying，不应放宽权限；测试改为在 claim 后回报前读取字节。

## 后果

- 本次无迁移、无生产代码变化，仅增加测试与文档。
- 真实验收仍需在 systemd/订单服务和持续流量下核对用户请求、消费者与业务数据；当前证据覆盖状态机、制品字节和链接隔离。
- PR CI 会继续在隔离 MySQL 上跑全部 IT，包括新增序列。

## 验证

隔离 MySQL `ReleaseRollbackMySqlValidationIT` 1 项覆盖好版本/回滚/坏版本与 consumer 链接；H2 全量 1308 项含 `ReleaseServiceTests` 20 项与 `ReleaseProvenanceTests` 8 项；susumonitor Linux 上 `deploy/release/test_node.py` 9 项通过。详情见[开发日志](../../../../docs/logs/20261215-发布回滚链路验证.md)。

## 适用范围

- `server/src/test/java/cloide/server/module/release/ReleaseRollbackMySqlValidationIT.java`
- `deploy/release/test_node.py`
- `docs/plans/20261112-M3A-应用构建部署与回滚.md`
- `docs/plans/20261215-发布回滚链路验证.md`
