# Agent 笔记：项目制品保留策略

状态：已实现

## 先说结论

项目负责人或平台管理员可以按项目设置制品保留天数。超过期限的制品只有在自己没有被任何发布、生产授权或签收证据引用时才会被删除；被引用的旧制品继续保留，避免回滚、审计或凭据复核时找不到对象。制品字节按 SHA-256 共享，删除一行后只有当所有项目都不再引用同一摘要时才删除内容字节。没有设置策略的项目不自动清理。

## 问题

合并后重测、人工上传或失败后重试会持续产生制品，其中一些从未进入发布。长期运行后库里的制品行和本地/S3 存储会不断增长。草率清理会破坏需要保留的历史链：发布回滚、生产授权复核、企业签收证据都需要按制品编号或摘要找到原对象，而内容寻址又让不同项目可能共享同一份字节。

## 决策

- 策略表 `project_artifact_retentions` 以 `project_id` 为主键，只保存 `retention_days`、最后设置人和 UTC 时间。没有行表示不自动清理，不用默认天数偷偷删旧制品。
- 读取策略沿用项目读权限，设置和清除要求项目负责人或平台管理员。天数必须在 1 到 3650 之间；不合法直接返回参数错误，不写库。
- 清理只考虑 `created_at` 早于 `now - retention_days` 的制品行。以下引用使它保留：
  - `project_releases` 里有任何环境、任何状态的发布引用；
  - `release_authorizations` 里有生产授权引用；
  - `project_acceptance_records` 的冻结证据 JSON 中出现这个制品 UUID（按 UUID 文本匹配，宁可多留不误删）。
- 每次清理按项目分批、按制品 ID 游标推进，单轮最多 20 批，避免一次事务处理过多行或饿死后续数据。
- 删除顺序是先在摘要锁内删制品行，再数全库是否还有同一 `sha256` 的行；只有计数为 0 才调用 `ArtifactFiles.delete`。本地删 `blob` 和空目录，S3 调用 DELETE，404 视为成功，便于清理重试。
- 上传流程在 `files.put` 到插入制品行之间持有同一个摘要锁，防止清理把刚完成写入但还没登记的共享字节删掉。锁是 JVM 内的分段锁，同一进程内按摘要串行，不同摘要不互相阻塞。
- 字节删除失败只记录告警并返回失败计数，不重新插入已删除的制品行；这种故障留下孤立字节，后续可以另做探测清理，但不能让已删行指向不存在的对象。
- 清理结果返回策略数、删除制品数、删除字节数、字节删除失败数，定时任务只记日志，异常不中断后续调度。

## 考虑过的备选方案

- 默认给所有项目套 90 天：升级后会悄悄删除从未设置过策略的项目的制品。
- 删除被旧发布引用的制品：会让回滚、告警关联和发布溯源中的制品链接变成悬空引用。
- 只删数据库行不删本地/S3 字节：存储不释放，保留策略达不到目的。
- 每次删行都直接删字节，不核对摘要引用：两个项目共享相同字节时会删掉另一个项目仍在用的对象。
- 只靠时间判断，不读签收证据 JSON：签收后再清理会让已冻结的签收证据指向不存在的制品。
- 为清理引入全局数据库表锁：会阻塞所有项目的上传，当前按摘要分段锁已足够保护单实例写入。

## 后果

- 设置策略后，只有未进入任何发布、授权或签收证据的过期制品会被释放；长期保留的已发布制品不会被自动删除。
- 制品字节只在完全无引用时删除，因此同一摘要的多个项目/作业仍能共用一份内容。
- 原实现只有单 JVM 内摘要锁；多实例跨进程摘要锁已由[制品摘要跨进程锁](../feature/2026-12-15-artifact-cross-process-locks.md)补齐为数据库租约锁（V103），真实多实例跨机并发压测仍待做。
- 删除字节失败会遗留孤立对象并在日志里给出摘要和行号，需要人工或后续巡检清理。
- 签收证据 JSON 里出现 UUID 就保留对应制品，文本匹配可能保守地多保留，不会误删。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=ArtifactRetentionServiceTests,ArtifactFilesS3Tests,ProjectPermissionMatrixTests
sh ./mvnw -B -ntp -Pmysql-validation -Dit.test=ArtifactRetentionMySqlValidationIT failsafe:integration-test failsafe:verify
```

覆盖策略读写与非法天数、只删过期未引用制品、发布/授权/签收引用保护、跨项目共享字节只删最后一行、清理幂等、权限矩阵，以及 S3 删除和重复删除 404。隔离 MySQL 8.4 上 V1–V89 迁移、V89 DDL、策略幂等写入和清理 SQL 方言用例通过。

## 适用范围

- `server/src/main/java/cloide/server/module/release/ArtifactRetentionService.java`
- `server/src/main/java/cloide/server/module/release/ArtifactRetentionController.java`
- `server/src/main/java/cloide/server/module/release/ArtifactBlobLocks.java`
- `server/src/main/java/cloide/server/module/release/ArtifactFiles.java`
- `server/src/main/java/cloide/server/module/release/ArtifactService.java`
- `server/src/main/java/cloide/server/client/storage/S3CompatibleObjectClient.java`
- `server/src/main/java/cloide/server/scheduler/ArtifactRetentionScheduler.java`
- `server/src/main/resources/db/migration/V89__project_artifact_retention.sql`
- `docs/openapi/openapi-release.json`
