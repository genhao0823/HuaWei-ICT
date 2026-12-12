# Agent 笔记：插入后回读必须用锁定读取

状态：已实现

## 先说结论

在事务里先 `INSERT … ON DUPLICATE KEY` 再把那一行读回来时，回读的语句必须带 `FOR UPDATE`。普通 `SELECT` 在并发重放同一个幂等键时可能读不到刚写入的行，调用方会拿到 500。今后新增「插入后回读」的写法，照 `ProjectRunStore.insertOrRead()` 和 `CodingService.create()` 写。

## 问题

事务方法开头往往先做一次普通查询，例如校验权限。MySQL 默认的隔离级别是可重复读（REPEATABLE READ，同一事务里多次读取看到同一份数据），第一次普通查询会建立读视图，之后普通查询都沿用这份视图。

两个请求带着同一个 `requestId` 并发到达时，先到的事务插入一行但还没提交。后到的事务读视图里没有这一行，它的插入要等先到的事务提交才能完成。提交之后它用普通查询回读，看到的仍是旧视图，结果为空。后端审计第一轮 #11 记录了这个缺陷，见[后端审计缺陷记录](../../../../docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md)。

## 决策

1. 插入之后回读同一行，一律用 `FOR UPDATE`。锁定读取读的是最新提交的数据，不受事务读视图限制。
2. 回读的条件用幂等键的全部列，不用自动生成的主键，因为并发的两次插入主键不同。
3. 回读之后比较请求参数与已保存的行，参数不同时返回冲突。

### 不要这样做

- 在 `INSERT … ON DUPLICATE KEY` 之后用普通 `SELECT` 回读。
- 依赖 H2 测试来发现这类问题。H2 的隔离行为与 MySQL 不同，这个缺陷只有在真实 MySQL 上才能复现，回归用例放在 `*MySqlValidationIT` 里。

## 考虑过的备选方案

- 把回读改成 `READ COMMITTED` 隔离级别。需要为单个事务改隔离级别，并且每个新入口都要记得这样做。锁定读取写在语句里，不依赖调用方。
- 插入之后直接返回请求里的内容，不回读。拿不到数据库默认值和时间戳，也发现不了参数不同的重放。
- 捕获空列表异常后重新查询。掩盖了根本原因，多一次往返。

## 后果

- 收益：同一个 `requestId` 的并发重放返回同一个任务，不再返回 500。
- 代价：回读时对这一行加排他锁，持有到事务结束。同一幂等键的并发请求在这里排队，这正是需要的行为。不同幂等键的请求互不影响。

## 验证

在隔离 MySQL 上验证并发重放，先后顺序由屏障固定：

```sh
cd server && RUN_MYSQL_VALIDATION_TESTS=true ./mvnw -Pmysql-validation verify -Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=CodingServiceMySqlValidationIT
```

H2 上的读取与冲突判定：

```sh
cd server && ./mvnw test -Dtest='CodingServiceTests'
```

## 适用范围

- `server/src/main/java/cloide/server/module/coding/CodingService.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunStore.java`
- `server/src/test/java/cloide/server/module/coding/CodingServiceMySqlValidationIT.java`
