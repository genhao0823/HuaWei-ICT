# Agent 笔记：项目作业日志保留策略

状态：已实现

## 先说结论

项目负责人或平台管理员可以按项目设置作业日志保留天数。超过期限的终态测试作业分段日志 `project_run_logs` 会被定时清理；作业本身、退出码、终态报告、步骤和状态事件保留，签收账本锚定的合并运行对应作业的日志永久保护。没有设置策略的项目不自动清理。

## 问题

测试作业每次运行都会写入分段日志，长期运行后 `project_run_logs` 持续增长。简单按时间删除会破坏签收证据所依赖的测试报告原文：签收冻结报告摘要时，原文仍留在作业日志上。因此清理必须只针对终态作业，并显式保护签收账本引用的作业。

## 决策

- 策略表 `project_run_log_retentions(project_id PK, retention_days, updated_by, updated_at)`；没有行表示不自动清理。天数范围 1–3650，非法返回 40002。
- 读取遵循项目读权限；设置和清除仅项目负责人和平台管理员。与制品保留策略（V89）保持同一边界。
- 清理按项目策略扫描：取 `created_at < now - days` 且 `status IN ('succeeded','failed','cancelled','uncertain')` 的 `project_runs`，按自增 id 游标分批（每批 100，每项目最多 20 批）。
- 每次清理前查询该项目 `project_acceptance_records` 关联 `project_merge_runs` 的 `job_id` 集合，命中则跳过删除；无论签收记录当前是 open、accepted 还是 rejected 都保守保护。
- 只执行 `DELETE FROM project_run_logs WHERE job_id=?`，不删 `project_runs` 行、不修改 `output`、`project_run_steps`、`project_run_events`。没有日志的作业不计入 `jobsCleaned`/`logsDeleted`，重复清理幂等。
- 定时任务按 `cloide.run-logs.cleanup-cron`（默认每天 03:30）触发，异常只记日志，不中断后续调度；清理方法加进程内互斥防重叠。

## 考虑过的备选方案

- 连同 `project_runs` 作业行一起删除：会丢失终态状态、退出码和报告，破坏发布与签收的引用关系。
- 删除 `project_runs.output` 减小体积：签收报告摘要覆盖输出与日志，保护签收作业时需要保留原文；保留 `output` 作为终态报告更简单。
- 只按 accept 状态保护：驳回或未签收的登记也可能指向证据，保守保护所有签收登记更安全。
- 按 job 直接查子查询 DELETE LIMIT：MySQL 对带子查询的删除有限制且难以跨批游标；按作业 id 游标选候选再逐作业删日志在两种数据库都清晰。
- 没有设置策略时用默认天数：升级后会删掉从未选择清理的项目的历史日志。

## 后果

- 设置策略后，老旧终态作业的日志分段会被释放，作业摘要、退出码和终态报告仍可查。
- 签收账本提到的合并运行日志不会被执行清理；要释放它们需要后续独立的数据导出/归档流程，不在本策略内。
- 未终态作业、最近创建但在窗口内的作业日志不被清理。
- 日志分段删除按作业进行，清理结果只报告作业数与日志行数，不单独记录每段日志。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=RunLogRetentionServiceTests,ProjectPermissionMatrixTests
```

覆盖策略读写、非法天数、过期未引用日志删除、未终态/新作业保留、签收账本作业保护、作业行保留、跨项目隔离、幂等清理与权限矩阵。隔离 MySQL 8.4 上已通过 V1–V92 迁移与清理用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/job/RunLogRetentionService.java`
- `server/src/main/java/cloide/server/module/job/RunLogRetentionController.java`
- `server/src/main/java/cloide/server/scheduler/RunLogRetentionScheduler.java`
- `server/src/main/resources/db/migration/V92__project_run_log_retention.sql`
- `docs/openapi/openapi-job.json`
