# Agent 笔记：数据库凭据热轮换

状态：已实现

## 先说结论

平台管理员可以把数据库新密码写入 `DB_PASSWORD_FILE` 指向的文件，调用 `POST /api/admin/database-credentials/reload` 后，服务把新密码写入 HikariCP 配置、软驱逐旧连接并用新连接执行 `isValid(2)` 核验；失败会恢复旧密码配置并返回 409。重载只留下不含密码的非敏感审计；真实数据库账号改密仍由部署方执行。

## 问题

此前平台数据库连接池的密码来自进程启动时的 `DB_PASSWORD`，数据库账号改密后必须重启中控才能让连接池使用新密码。重启会中断控制面连接和定时任务，也给滚动维护带来窗口。凭据又不能通过管理 API 明文提交或保存。

## 决策

- 新增可选属性 `cloide.database.credential-file`（环境变量 `DB_PASSWORD_FILE`，要求绝对路径）。进程启动仍使用 `DB_PASSWORD`；密码文件只在管理员触发重载时读取。文件去除首尾空白后要求非空、≤256 字符、无控制字符；不接收调用方提交的密码。
- `DatabaseCredentialService` 通过 `DataSource instanceof HikariDataSource` 且 MXBean 为 `HikariConfig` 取得连接池配置；把新密码 `setPassword`，然后 `softEvictConnections()` 标记旧连接可驱逐，再用 `getConnection().isValid(2)` 确认新连接可用。若校验失败，恢复旧密码并再次软驱逐，返回 409 `database_credential_rejected`；不落审计行。
- V102 新增 `database_credential_rotations`：`rotation_id`、`actor_id`、`request_id` 幂等唯一、`changed`、`rotated_at`。不保存密码、摘要或文件路径。相同请求号重放返回原记录，不重复读取文件或切换连接池；不同请求号可再次重载。
- 路由 `/api/admin/database-credentials/reload` 与 `/rotations` 受 `/api/admin/**` 管理员边界保护，服务内还调用 `ProjectAccess.requireAdmin()`。默认 `DB_PASSWORD_FILE` 为空，未配置时 reload 返回 409 且不改变连接池。
- 旧连接通过 soft eviction 处理：活动事务在借出的旧连接上完成，后续借出会关闭被标记的连接并用新密码新建。MySQL 改密不会自动踢掉既有会话，因此必须软驱逐并验证新连接。多实例中控各自有独立连接池，需要逐实例调用。

## 考虑过的备选方案

- 管理员 API 直接提交新密码：密码会经过请求体、日志和浏览器，扩大泄露面；只从部署方维护的文件读取。
- 启动时直接读取密码文件替代 env：入口不一致，且已有部署只配置 `DB_PASSWORD`；保留启动 env、以文件作为热重载来源兼容现有安装。
- 修改 MySQL 账号密码并在平台内自动执行 `ALTER USER`：需要更高数据库权限，且企业 RDS 账号管理与应用权限边界不同；部署方按现有流程改密后再热重载。
- 只改 Hikari 配置不驱逐连接：旧连接池可能继续复用旧会话，无法证明新密码可认证；软驱逐并用新连接校验。
- 审计保存密码摘要：密码熵可能不足，公开摘要会降低离线猜测成本；只记录 `changed` 布尔值和时间。

## 后果

- 改密窗口不再必须重启，但冷启动前仍需同步更新 `server.env` 的 `DB_PASSWORD` 与密码文件；文件与 env 不一致时启动失败。
- 失败重载会恢复旧连接池配置；如果数据库侧已经撤销旧密码，恢复后旧池也无法建立新连接，管理员需修正文件后再次调用。
- 多实例逐台重载期间新旧凭据可能短暂并存；企业应按实例数量安排切换顺序并保留旧密码备份。
- 真实 RDS/主从账号改密与连接池演练未做；不提供自动清理审计表策略。

## 验证

H2 `DatabaseCredentialTests` 覆盖 Hikari 配置更新、软驱逐、幂等重放、文件缺失/不可读/非法、非 Hikari 数据源、校验失败回退和权限；隔离 MySQL `DatabaseCredentialMySqlValidationIT` 创建临时 MySQL 账号，改密后通过真实 HikariCP 连接池热重载并验证新连接可用、旧密码登录失败。详情见[开发日志](../../../../docs/logs/20261215-数据库凭据热轮换.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/system/DatabaseCredentialService.java`
- `server/src/main/java/cloide/server/module/system/DatabaseCredentialController.java`
- `server/src/main/resources/db/migration/V102__database_credential_rotations.sql`
- `server/src/main/resources/application.yml`
- `docs/openapi/openapi-system.json`
- `docs/ops-manual/cloide-shell-Server-部署安装手册.md`
