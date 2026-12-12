# cloide-shell Server 升级与回滚手册（MVP-8）

**适用范围**：Java 后端版本升级、失败回滚与决策边界。
**核心原则**：**JAR 可回滚，数据库不可回滚**（Flyway 迁移只进不退）；升级前数据库备份是硬性前置。

升级到 2026-12-12 之后的版本，还要看第五节「数据库时区固定为 UTC」。

---

## 一、升级前置（不可跳过）

1. **数据库备份必须先行**：执行《备份与恢复手册》的 `backup.sh`，确认备份文件非空且 `gzip -t` 通过，并**异地留存一份**。
2. **确认密钥可用**：`/etc/cloide/server.env` 存在且 0600；若密钥丢失，升级后旧 SSH 凭据密文将无法解密（见《备份与恢复手册》§密钥）。
3. 保留最近 N 个 RELEASE_ID（建议 ≥2），发布目录只读（`root` 属主）。

## 二、标准升级流程

```bash
# 1) 备份（硬性前置）
sudo bash /opt/cloide/deploy/backup.sh --dir /var/backups/cloide

# 2) 构建并上传新版本
#    开发机: cd server && ./mvnw clean package -DskipTests
sudo install -d -o root -g root /opt/cloide/releases/RELEASE_ID_NEW
#    上传 cloide-server-0.0.1-SNAPSHOT.jar 到该目录

# 3) 切换软链并重启
sudo ln -sfn /opt/cloide/releases/RELEASE_ID_NEW/cloide-server-0.0.1-SNAPSHOT.jar \
             /opt/cloide/server/cloide-server.jar
sudo systemctl restart cloide-server

# 4) 验证
sudo journalctl -u cloide-server -n 50 --no-pager        # 启动无 ERROR
curl -s http://127.0.0.1:18080/api/health
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18080/api/ready   # 200
# Flyway 迁移：journalctl 中出现 "Successfully applied N migrations" 视为新迁移已应用
# 按《部署安装手册》§六 验收清单抽查关键项（verify-alert-ws / verify-outbox）
```

升级期间行为：`systemctl restart` 约 5-30 秒（JVM 启动 + Flyway 迁移），期间 health 短暂不可达属预期；Agent 会按指数退避自动重连（Go Agent 内置重连）。

## 三、回滚边界与决策矩阵

| 场景 | JAR 回滚 | 数据库回滚 | 结论 |
|---|---|---|---|
| 新版本启动失败（配置/代码错误） | ✅ 软链切回旧版 | 不需要 | 纯代码回滚，数据未受影响 |
| Flyway 迁移成功但业务异常 | ✅ 软链切回旧版 | ❌ 不可自动回滚 | **必须从备份恢复数据库**（新迁移已写入 `flyway_schema_history`，旧 JAR 无法识别新 schema） |
| 迁移中途失败 | 视情况 | 视情况 | **立即停服评估**：备份完整则可整库恢复；否则联系专业 DBA |
| 密钥/配置损坏 | ✅ 恢复 server.env | 不需要 | 从备份恢复 `server.env`（见《备份与恢复手册》） |

**数据库回滚的唯一途径是备份恢复**：
```bash
# 停止应用 -> 恢复数据库 -> 启动应用（详细步骤见《备份与恢复手册》§恢复）
sudo systemctl stop cloide-server
sudo bash /opt/cloide/deploy/restore.sh --backup /var/backups/cloide/xxx.tar.gz
sudo systemctl start cloide-server
```

> ⚠️ Flyway 语义：迁移脚本一旦在任意环境执行过即不可修改（校验和变化会导致 `validate` 失败）；修复迁移必须新增 V 版本脚本，禁止编辑历史迁移。

## 四、RabbitMQ 升级注意（MVP-10 依赖）

1. **版本匹配**：RabbitMQ 4.3 要求 Erlang 27.x；**Erlang 29 与 RabbitMQ 4.3 不兼容**（horus 机制启动失败，本机验收实测）。升级前核对官方版本矩阵。
2. **拓扑幂等**：Exchange/Queue/DLX/DLQ 由 `RabbitMqTopologyConfig` 声明式创建，broker 重启/升级后自动重建，无需手工声明；升级 broker 不影响后端连接（spring-rabbit 自动重连）。
3. **停机影响**：Broker 停机期间指标照常落库，outbox 事件退避堆积；Broker 恢复后**自动补发**（MVP-10 三阶段验收证据，见 旧项目开发日志）。`/api/ready` 返回 50301（存活但未就绪），应用不退出。
4. 升级 broker 前建议 `rabbitmqctl list_queues` 记录积压基线，升级后对比确认无消息丢失。

## 五、数据库时区固定为 UTC（2026-12-12 起）

从这个版本起，应用把数据库会话时区固定为 UTC，并在启动时自检。升级到这个版本时要看下面三节。这一版没有新增数据库迁移。

### 5.1 启动自检

应用的每条数据库连接都按 UTC 工作，数据库生成的时间（列默认值 `CURRENT_TIMESTAMP`、`ON UPDATE CURRENT_TIMESTAMP`、SQL 里的 `NOW()`）也都是 UTC。启动时校验会话时区和 JDBC 驱动的连接时区，不是 UTC 就拒绝启动，日志里是这样一条：

```text
IllegalStateException: 数据库会话时区不是 UTC（相差 28800 秒）。应用按 UTC 读写时间，请确认数据源 URL 带 connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true
```

遇到这条时，检查有没有别处覆盖了数据源 URL（环境变量 `SPRING_DATASOURCE_URL`、外置的 `application-*.yml`），去掉覆盖，用 `application.yml` 里的 URL。MySQL 服务器自己的时区不用改，也不要求它装载时区表。变量 `DB_TIMEZONE` 已删除，旧的 `server.env` 里留着也不再生效。

### 5.2 升级前的时间数据（可选修复）

升级前 MySQL 默认时区是 `Asia/Shanghai` 的部署（Docker Compose 默认就是），数据库生成的时间列存的是上海墙上时间，比真实时间快 8 小时。应用自己写入的时间列一直是 UTC。升级不会自动改存量数据，表现是：升级后约 8 小时内，按时间排序时新旧记录会交错；升级前留下的记录，时间显示快 8 小时。

要不要修复，用 mysql 客户端直接连库判断，升级前后都可以：

```sql
SELECT TIMESTAMPDIFF(HOUR, UTC_TIMESTAMP(), NOW());
```

返回 0 不需要处理。返回 8 可以执行可选脚本 `deploy/server/upgrade-2026-12-12-db-time-to-utc.sql`。它只处理 40 个「只由数据库生成、应用从不显式写入」的列，脚本开启事务但不包含 `COMMIT`，要人工核对预览结果后再提交。**执行前必须备份**，并且**必须在旧版本已停止、新版本还没启动之间执行**，完整步骤和回滚注意见脚本开头的说明。

不执行也可以：偏差只留在升级前的记录上，随保留期清理逐步消失。

### 5.3 升级瞬间在途数据的一次性影响

有几处代码按时刻写时间（`Timestamp.from(instant)`），这些列跟随驱动的连接时区，升级前是上海时间，升级后是 UTC。升级前写入的行在升级后会读成晚 8 小时。5.2 的脚本不处理它们，因为它们不满足「只由数据库生成」。影响都是一次性的：

- 升级时正在运行的编码任务，如果节点之后不再心跳，转「待核实」会晚最多 8 小时；节点继续心跳则在下一次心跳就恢复正常。
- 升级前签发、还没过期的模型网关租约，旧令牌的有效期最多多出 8 小时，并且只在对应任务仍在运行时有效。
- 升级前的模型调用记录，时间显示晚 8 小时。

升级前创建的排队任务，超时取消的时间也会晚 8 小时；这一项取决于 `created_at`，执行 5.2 的脚本后消失。

想完全避开前两项，选没有运行中任务的时候升级。
