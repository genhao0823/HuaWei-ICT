# Agent 笔记：数据库会话时区固定为 UTC，启动时自检

状态：已实现

## 先说结论

应用和数据库之间的时间只有一个口径：DATETIME 列里存的是 UTC 时间字面量。为此应用把每条连接的会话时区固定成 UTC，数据库生成的时间（列默认值 `CURRENT_TIMESTAMP`、`ON UPDATE CURRENT_TIMESTAMP`、SQL 里的 `NOW()`）也因此是 UTC。启动时校验会话时区和 JDBC 驱动的连接时区，不是 UTC 就拒绝启动。今后读写时间遵守两条：按字面量读写用 `LocalDateTime`；需要比较「当前时间」时，参数取 `LocalDateTime.now(clock)`（`clock` 是 UTC 时钟），不要在 SQL 里用服务器时区的函数做判断，也不要用 `getTimestamp().toLocalDateTime()` 读字面量。

## 问题

应用统一用 UTC 时钟，以不带时区的时间字面量写库。数据库生成的时间却取决于会话时区。官方部署里 MySQL 是 `Asia/Shanghai`，于是同一条告警记录里，应用写入的 `triggered_at` 是 UTC，数据库生成的 `created_at` 快 8 小时。有实际后果的是命令超时扫描（约晚 8 小时才生效）和终端最长会话时长（8 小时变成 16 小时）。旧的连接参数 `serverTimezone` 只影响驱动对 `Timestamp` 类参数的换算，不改会话时区。审计在真实环境实测，见[后端审计缺陷记录](../../../../docs/bug-fix/20261123-后端审计缺陷记录-第一轮.md) #09。

## 决策

1. 数据源 URL 用 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`。驱动对 `UTC` 发的是数字偏移 `+00:00`，所以不要求 MySQL 装载时区表；按名字设置别的时区则要求装载。
2. 启动自检放在 `DatabaseTimeZoneGuard`，由 `DatabaseTimeZoneConfig` 在 Bean 创建期调用。它查两项：会话时间相对 UTC 的偏差；把数据库自己的 UTC 时间经驱动写成参数再读回的偏差。两项都不用应用时钟。
3. 读字面量一律用 `getObject(列, LocalDateTime.class)`。`getTimestamp().toLocalDateTime()` 会先按连接时区解释字面量，再按 JVM 默认时区还原，连接时区是 UTC 而 JVM 不是时，结果偏移一个时区差。
4. 按时刻写参数的代码（`Timestamp.from(instant)`）保留，它们跟随连接时区，连接是 UTC 时写入的就是 UTC 字面量。
5. JVM 默认时区不动。定时任务的 cron 表达式按它解释，改了会移动现有任务的触发时刻。

### 不要这样做

- 在 SQL 里用 `NOW()`、`CURRENT_TIMESTAMP` 和应用写入的参数比较之后，又不确认会话时区。现在会话时区固定是 UTC，所以这样比较是安全的；自检失败时不要绕过，先修数据源 URL。
- 在别的数据源上复用这套 SQL。例如新起一个直连库的脚本或工具，它的会话时区是服务器默认值，`NOW()` 就不是 UTC。需要比较时用 `UTC_TIMESTAMP()`。
- 用 `rs.getTimestamp(col).toLocalDateTime()` 或 `rs.getTimestamp(col).toInstant()` 读取应用按字面量写入的列。前者依赖 JVM 时区，后者要求写入方也是按时刻写的。
- 给无数据库的整上下文测试接真实自检。这些测试把 `JdbcTemplate` 换成了替身，自检结果也要换成替身（`@MockitoBean(types = DatabaseTimeZoneGuard.Verified.class)`）。

## 考虑过的备选方案

- 只改写法的 `serverTimezone=UTC`，不强制到会话。这只改驱动的换算，数据库生成的时间仍按服务器时区，缺陷照旧。实测这种连接上 `NOW()` 仍比 `UTC_TIMESTAMP()` 快 28800 秒。
- 把所有按时刻写参数的 JDBC 代码也改成 `LocalDateTime` 字面量。口径会更单一，但这次修复后它们写入的已经是 UTC，改了没有功能差别，只是扩大改动面。留给后续重构。
- 迁移存量数据，随升级自动把偏 8 小时的列减回去。升级前应用写入的列和数据库生成的列口径不同，还有的部署本来就在 UTC 下运行，自动迁移无法判断哪一行是哪种情况。所以存量不迁移，只提供一个可选脚本，由运维先确认再执行。

## 后果

- 收益：接口返回的时间不再有的对、有的快 8 小时；命令超时扫描、终端最长会话时长、保留期清理都按真实时间生效。
- 代价一：升级前由数据库生成的时间列保留 8 小时偏差，随保留期清理逐步消失。想纠正可以执行 `deploy/server/upgrade-2026-12-12-db-time-to-utc.sql`，步骤和前提见《升级与回滚手册》第五节。
- 代价二：升级前按时刻写入的列（编码任务的 `last_seen`、模型网关的租约和调用记录）升级后会读成晚 8 小时。影响是一次性的，这些列不在可选脚本里，因为它们由应用显式写入。
- 代价三：数据源 URL 被别处覆盖成非 UTC 时，应用启动失败而不是带着偏差运行。

## 验证

- `./mvnw test -Dtest='DatabaseTimeZoneGuardTests,CloideShellApplicationTests,AdminUserControllerTests,AuthControllerTests,ServerControllerTests,SystemControllerTests'`：自检在会话或驱动不是 UTC 时抛异常并停止后续查询；无数据库的整上下文测试用替身照常加载。
- `./mvnw -Pmysql-validation verify`（隔离 MySQL，一次性实例带 `TZ=Asia/Shanghai` 启动）：`DatabaseTimeZoneMySqlValidationIT` 检查实例默认时区不是 UTC、应用连接池的会话时区是 UTC、数据库生成的时间等于 UTC 时间、超时扫描能命中 90 秒前的运行；另起旧 URL 的连接做对照，并确认自检拒绝它。`MiddlewareMySqlValidationIT` 检查 `reported_at` 读成 UTC 字面量。

## 适用范围

- `server/src/main/resources/application.yml`
- `server/src/main/java/cloide/server/config/DatabaseTimeZoneConfig.java`
- `server/src/main/java/cloide/server/config/DatabaseTimeZoneGuard.java`
- `server/src/main/java/cloide/server/module/middleware/MiddlewareStore.java`
- `server/src/main/java/cloide/server/module/project/service/NodeCapabilities.java`
- `deploy/server/upgrade-2026-12-12-db-time-to-utc.sql`
- `docs/ops-manual/cloide-shell-升级与回滚手册.md`
