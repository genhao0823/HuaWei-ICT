# Agent 笔记：制品摘要跨进程锁

状态：已实现

## 先说结论

制品上传登记和保留清理删除字节现在按 SHA-256 摘要在多个中控进程间串行：`artifact_digest_locks` 表为每个摘要保存持有者 UUID 和 UTC 租约到期时间，取得租约才执行文件/对象写入或删除，结束或异常时释放；租约过期后可被其他实例接管。原来单 JVM 的分段锁被数据库租约替代，旧的分段锁不再承担互斥。

## 问题

制品字节按 SHA-256 内容寻址，多项目和重复上传可能共享同一份字节。上传流程在写入字节后再插入制品行，保留清理先删行再在没有其他行引用时删除字节。原来的 `ArtifactBlobLocks` 只在单个 JVM 内按摘要加锁；多实例中控部署后，一个实例正在清理删除字节时，另一个实例可以把同一摘要写入或登记，产生悬空引用或误删共享对象。保留策略计划明确把跨进程摘要锁列为后续多实例缺口。

## 决策

- 新增 V103 表 `artifact_digest_locks(digest CHAR(64) PRIMARY KEY, owner_id CHAR(36), locked_until DATETIME(6), updated_at DATETIME(6))` 和 `locked_until` 索引。租约默认 10 分钟，等待默认 30 秒，轮询 25ms；测试可传更短等待便于验证超时。
- 取得租约先执行 `UPDATE ... WHERE digest=? AND locked_until <= now`，若更新 1 行成功；否则 `INSERT`，主键冲突说明有未过期持有者，则等待并重试直到超时。时间使用调用方 `Clock` 的 UTC 墙钟写 DATETIME；等待使用 `System.nanoTime` 计算真实截止，避免测试固定时钟导致死等。
- 释放用 `DELETE ... WHERE digest=? AND owner_id=?` 保证过期后被他人接管时旧持有者不会删除新租约。释放异常只记录 WARN，租约到期后自然可接管，不掩盖已完成的业务动作。
- `ArtifactService.upload`、`uploadFromNode` 与 `ArtifactRetentionService.remove` 都传入 `jdbc` 和 `clock` 使用数据库锁；清理删除孤立租约只清理 `locked_until` 早于当前 1 小时的行，避免普通到期锁被提前删掉。
- 上传仍按“写入字节 → 插入制品行”顺序持锁；清理仍按“删除制品行 → 统计摘要引用 → 无引用才删字节”顺序持锁，与原有语义一致，只是锁的范围从 JVM 扩展到共享数据库。
- 单测和 H2 fixture 增加 V103；隔离 MySQL 用例验证真实两连接互斥与释放后取得，以及 V103 列/索引。

## 考虑过的备选方案

- MySQL `GET_LOCK`/`RELEASE_LOCK` 连接级锁：依赖连接生命周期，H2 不支持，且持锁连接管理复杂；数据库行租约对 MySQL/H2 行为一致，也便于观察和过期接管。
- 继续只在单 JVM 加分段锁：多实例下会跨进程失效，是本项要关闭的缺口。
- 使用全局数据库表锁：会阻塞所有摘要的上传和清理，粒度太粗；按摘要主键行锁只串行同一份字节。
- 让清理失败重试时自动保留所有旧字节：会让存储长期膨胀且无法在无引用时释放；当前按摘要锁先安全删除，字节删除失败只记失败计数。
- 无限租约/不设过期：进程崩溃会永久阻塞该摘要，因此使用时间租约并清理过期行。

## 后果

- 多实例同时上传/清理同一摘要不再互相踩踏；不同摘要可以并行。
- 租约是时间租约，若单个上传或清理操作超过 10 分钟可能被其他实例接管；极大制品或极慢对象存储应按实际耗时评估参数。
- 旧分段锁移除后，单元测试需要真实数据库表 V103；所有使用上传/清理的 H2 fixture 已加载该迁移。
- 真实跨机压测与极端慢存储演练仍待做；不改变保留策略的引用保护和接口。

## 验证

H2 `ArtifactBlobLocksTests` 覆盖持锁期间互斥、等待超时、成功/异常释放和过期租约接管；`ArtifactRetentionServiceTests`、`ArtifactMergeGateTests`、`ReleaseServiceTests` 和 `ProjectPermissionMatrixTests` 回归通过；隔离 MySQL `ArtifactRetentionMySqlValidationIT` 验证 V103 DDL、跨 MySQL 连接互斥/超时/释放后取得。详见[开发日志](../../../../docs/logs/20261215-制品摘要跨进程锁.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/release/ArtifactBlobLocks.java`
- `server/src/main/java/cloide/server/module/release/ArtifactService.java`
- `server/src/main/java/cloide/server/module/release/ArtifactRetentionService.java`
- `server/src/main/resources/db/migration/V103__artifact_digest_locks.sql`
