# Agent 笔记：告警规则删除或停用时收口它的状态行

状态：已实现

## 先说结论

删除或停用告警规则时，同一次事务里把这个规则未恢复的告警置为已恢复、删掉它的状态行，并发恢复事件。另外每天告警清理那一轮先做一步对账，把「规则已停用、已删除或不存在」却还留着的状态行收掉。今后凡是新增让规则失效的入口，都必须调用评估服务的「按规则收口」。直接改 `alert_rules` 的 `deleted` 或 `enabled` 而不收口，会留下永远不会恢复的告警，只能等对账兜底。

## 问题

告警状态行（`alert_states` 表，每条规则在每台服务器上至多一行，记录「当前是否越界」和它绑定的告警记录）只在评估器评估到对应规则时才会被恢复。评估器只加载启用的规则。删除规则只做软删除，停用规则只改启用标记。于是正在越界的告警在规则失效后没人再处理：记录一直是未恢复，未读数只增不减。审计在真实环境实测，见[后端审计缺陷记录](../../../../docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md) #17。

## 决策

1. 收口逻辑放在评估服务里（`resolveStatesForRule`），复用原有的恢复路径：绑定了告警记录的置为已恢复并发恢复事件，没绑定记录的逃逸窗口计数行直接删。规则服务的删除和停用在同一事务里调用它。
2. 收口用锁定读取状态行（`selectByRuleId` 带 `FOR UPDATE`）。告警持续越界时，评估器每次上报都给状态行加版本号。按快照读到的旧版本去删会删不到，接口报并发冲突并回滚。
3. 每日告警清理先对账（`reconcileStatesOfInactiveRules`），每轮最多 1000 行。它负责两类同事务收口管不到的行：升级前留下的存量孤儿；删除或停用的事务提交之后，并发评估才写入的行。对账失败只记日志，不影响同一轮的保留期清理。

### 不要这样做

- 在别处直接 `UPDATE alert_rules SET enabled = 0` 或 `deleted = 1` 而不收口状态行。
- 在收口或对账里吞掉乐观锁冲突。冲突上抛，事务回滚后由调用方重试，与评估路径一致。
- 在事务之外调用 `selectByRuleId`。它是锁定读，只在收口规则的事务里使用；普通读取用 `selectByServerId`。

## 考虑过的备选方案

- 不加对账，只做同事务收口。改动最小，但升级前留下的孤儿行没有人处理；并发评估在删除事务提交后写入的状态行也会留下。这两种行的表现和修复前一样。
- 在评估路径上对规则行加共享锁，让删除和停用等到正在进行的评估提交之后再读状态行，彻底关闭并发窗口。每条指标消息都要多一次锁定读，换来的只是把「下一次对账时收口」提前成「立刻收口」，所以选对账。
- 对账每行一个事务，单行冲突不影响整批。规则已失效时评估器不会再改它的状态行，对账撞上并发写入的概率很低，一批一个事务足够；冲突时整批回滚，下一轮重试。

## 后果

- 收益：停用或删除规则后，未恢复的告警立即变为已恢复，未读数随之减少。重新启用后再次越界能重新触发，不会沿用旧状态。
- 代价一：收口会登记恢复事件，但规则已停用或已删除时，恢复通知的消费者按「规则不可用」跳过，不发外部通知。停用规则的表现是未恢复的告警消失，不是收到一条恢复通知。
- 代价二：并发窗口里留下的行要到下一次告警清理才收口（`cloide.alert.record-cleanup-cron`，默认每天 3 点）。

## 验证

- `./mvnw test -Dtest='AlertRuleServiceTests,AlertEvaluationServiceTests,AlertRuleCloseLifecycleMybatisTests,DataCleanupSchedulesTests'`：规则服务在删除和停用时调用收口；计数行直接删、活跃告警发恢复事件；对账只处理规则失效的行且受条数上限约束；调度入口先对账再清理，对账失败不阻塞清理。其中 `AlertRuleCloseLifecycleMybatisTests` 用真实 Mapper XML 加 H2 重放缺陷卡片的步骤。
- `AlertRuleMySqlValidationIT`（隔离 MySQL，`-Pmysql-validation`）：锁定读挡住并发的评估写入；软删除与收口在同一事务，收口失败时规则保持未删除；对账 SQL 只收口规则已停用的行。行锁和事务只有 MySQL 能验证。

## 适用范围

- `server/src/main/java/cloide/server/module/alert/service/AlertEvaluationServiceImpl.java`
- `server/src/main/java/cloide/server/module/alert/service/AlertRuleServiceImpl.java`
- `server/src/main/java/cloide/server/module/alert/mapper/AlertStateMapper.java`
- `server/src/main/resources/mapper/alert/AlertStateMapper.xml`
- `server/src/main/java/cloide/server/scheduler/DataCleanupSchedules.java`
