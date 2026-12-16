# Agent 笔记：首管理员先消费令牌再标记初始化

状态：已实现

## 先说结论

在空库上注册首管理员时，服务在一个事务里先消费初始化令牌，再写入管理员已初始化标记。两次更新都检查影响行数。

## 问题

令牌消费 SQL 限定管理员尚未初始化。更新顺序颠倒时，令牌有效也会因影响行数为零而回滚，导致干净安装无法登录。历史部署材料在 11 月 9 日记录了此问题，11 月 12 日在当前实现修复并复验。

## 决策

保留初始化记录的行锁和事务边界。在获取该行后验证令牌，消费成功才标记初始化并完成注册。任何竞争失败均按原事务回滚。

多实例首次启动也必须复用这条事务边界（2026-12-16 补充，附录 A U28）：`BootstrapTokenServiceImpl.ensureTokenReady()` 先通过 `selectForUpdate()` 锁住 `auth_bootstrap_state.id=1`，自动生成再调用 `saveBootstrapTokenIfEmpty()`，SQL 只允许密文仍为空且管理员未初始化时写入。条件更新返回 0 时重读锁定行；如果已有胜方密文，只解密并展示胜方令牌，不能继续打印本实例已经落选的随机值。`AUTH_BOOTSTRAP_TOKEN` 是部署者显式覆盖，仍走允许覆写的 `saveBootstrapToken()`。

自动令牌可选有效期由 `cloide.security.bootstrap-token-ttl-hours` 控制，默认 0 永不过期，保持升级前行为。只有未显式预置令牌时才判断生成时间；开启后过期令牌注册失败，下一次启动会轮换并打印新横幅。开发时不要给显式预置令牌套自动过期规则，也不要用无锁 `selectState()` 判断后自动生成。

## 考虑过的备选方案

移除消费 SQL 的未初始化判定会放宽并发时的限制。只改测试数据会掩盖空库安装的实际失败。

只在自动生成路径加 Java 进程内锁不能协调多个中控实例，只保留无锁读取再覆盖也会让先启动实例的横幅立即失效。默认给所有令牌强制有效期会改变已有部署和显式预置语义，因此 TTL 默认关闭。

## 后果

全新安装支持一次成功注册。重复尝试不能重新获取管理员身份。

多实例冷启动会在唯一状态行上短暂串行。自动令牌 TTL 默认关闭，不会在升级当天让既有未消费令牌突然失效；开启后，缺少生成时间的历史密文按异常态拒绝。

## 验证

运行 UserServiceTests 检查两次更新的顺序；[双机验收](../../../../docs/logs/20261112-中控与内网节点作业双机验收.md)包含从空库注册并登录。

`BootstrapTokenServiceImplTests` 覆盖行锁读取、并发条件写入落败后的胜方重读、过期拒绝、TTL=0 与显式预置兼容以及重启轮换。`AuthBootstrapTokenMySqlValidationIT` 用两个独立事务和开始屏障验证真实 MySQL 的条件 UPDATE 与多实例启动收敛，结束后恢复状态行。

## 适用范围

适用于 `server/src/main/java/cloide/server/module/auth/service/BootstrapTokenServiceImpl.java`、`UserServiceImpl.java`、`server/src/main/resources/mapper/auth/AuthBootstrapStateMapper.xml`，以及以空库或多实例启动的安装验收。
