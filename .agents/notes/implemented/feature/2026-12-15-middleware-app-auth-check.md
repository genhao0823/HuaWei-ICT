# Agent 笔记：中间件应用级认证检查

状态：已实现

## 先说结论

应用账号认证检查由持有实例目录的中间件节点执行：节点用实例目录里的 `app` 凭据登录 PostgreSQL、Redis 或 RabbitMQ，中控只保存检查记录和节点回报的布尔结果。中控不接收、保存或返回应用凭据，也不接受调用方直接提交认证结果。

## 问题

已有连接检查只做发布节点到备份回执监听地址的 TCP 拨测，不能证明应用账号密码正确、角色存在或权限可用。M3B 明确保留“应用级认证仍未做”。中控不是业务应用，不应持有或保存数据库、缓存、消息队列的应用密码；企业密钥系统负责给应用分配这些凭据。

## 决策

- 认证检查挂在服务依赖上，API 为 `GET/POST /api/projects/{projectId}/operations/dependencies/{dependencyId}/auth-checks`。发起只收幂等 `requestId`，由中控解析依赖对应实例和持有它的中间件节点。
- 复用 `middleware.ops.v1` WebSocket 连接，新增 `middleware.auth_check`、`middleware.auth_accepted`、`middleware.auth_result`、`middleware.auth_result.ack` 帧；不带密码。节点只读取管理员清单里登记的实例目录，执行 `instance.py auth-check`。
- `instance.py auth-check` 从实例目录读取 `app` 凭据并校验 64 位十六进制格式，通过标准输入传给容器内命令：PostgreSQL 执行 `SELECT 1`、Redis 以 `orders_app` 用户执行 `PING`、RabbitMQ 调用 `rabbitmqctl authenticate_user`。脚本不输出密码；失败给出有界且不含凭据的说明。
- V104 `project_connection_auth_checks` 记录检查，按 `(project_id, actor_id, request_id)` 幂等；`authenticated` 在节点回报前为空。成功返回 `true` 并清空说明；失败必须有非空说明；相同终态重放幂等，不同终态冲突；截止时间 5 分钟加 5 分钟宽限后无回执记 `uncertain/deadline_exceeded`。
- 节点排空时尚未下发的检查记 `cancelled/node_draining`；派发阶段发现实例登记已移除记 `failed/instance_not_found`，不伪造认证结果。检查只读，不修改中间件数据。真实容器演练暴露官方 PostgreSQL 镜像默认回环 host `trust` 会让错误密码假通过；因此新实例 compose 使用 `POSTGRES_HOST_AUTH_METHOD=scram-sha-256`，且 `up` 对实例执行 `harden_postgres_auth`：保留容器内 local socket 管理员维护，把回环 host 改为 `scram-sha-256` 并补齐通用 TCP 规则后重载，已初始化实例下次 `up` 同样收紧。
- 与现有 TCP 连接检查分开：TCP 是否通和账号是否能登录是两个证据，调用方可以分别发起。

## 考虑过的备选方案

- 中控保存应用凭据并直接连接数据库/Redis/RabbitMQ：会把业务密码复制进平台数据库和备份，扩大泄露面，也违背企业密钥系统分配业务凭据的边界。
- 让发布节点持有或读取中间件实例目录的应用密码：应用节点只应持有自己的业务凭据，不应跨机访问中间件管理员目录；实例目录在中间件节点本地。
- 在帧 payload 里传密码：可能进入 WebSocket 日志、代理或数据库，改为节点本地读取，密码只经标准输入交给容器内客户端。
- 复用备份/恢复账本记录认证检查：认证检查无需持久执行账本，失败由中控截止时间收敛；使用独立帧和表，避免与需要恢复证据的备份恢复作业混用状态机。
- 把 TCP 拨测与认证检查合并成一个成功条件：排障时无法区分网络不通和账号密码错误；保持两个独立检查记录。

## 后果

- 应用级认证仍不经过业务应用进程；它证明中间件上的应用账号可用，业务应用到中间件的真实访问仍取决于业务配置与密钥引用。
- 旧 Agent 不认识新帧，不支持认证检查；中控排队检查会在宽限后变为 `uncertain`，升级 Agent 后重试即可。
- 节点重复收到同一 `check_id` 时忽略正在运行的检查；结果丢失后中控可能重派，认证检查只读，重复执行不会改数据。
- 说明固定限 64 字符且清理控制字符；RabbitMQ 容器内短暂进程参数含密码，属于容器内管理员本地事实，脚本 stdout/stderr 和帧中不输出密码。
- 已在真实 PostgreSQL、Redis 缓存/持久型和 RabbitMQ 一次性实例上验证正确凭据通过、错误凭据拒绝及恢复目标可认证，并清理容器/卷/网络/临时目录；PostgreSQL 的默认 loopback `trust` 假通过问题已随此验证修复。真实业务应用路径与企业密钥系统接入仍待复验。

## 验证

H2 `OperationsTests` 覆盖发起、幂等、派发字段、接单、错误节点、失败冲突、成功清空说明、节点排空、权限与跨项目隔离，以及实例缺失和截止超时；`MiddlewareAuthChannelTests` 覆盖新帧路由与确认；Go `internal/middleware/auth_test.go` 覆盖 Agent 接受/结果帧、非法请求和说明截断；隔离 MySQL `ConnectionAuthCheckMySqlValidationIT` 覆盖 V104 DDL 与完整状态流；`deploy/middleware/smoke.py` 在 CI 与 susumonitor 真实四类中间件容器上验证源实例/恢复目标正确凭据通过、错误凭据拒绝且不泄露密码。详情见[开发日志](../../../../docs/logs/20261215-中间件应用级认证检查.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/operations/ConnectionAuthCheckService.java`
- `server/src/main/java/cloide/server/module/operations/OperationsController.java`
- `server/src/main/java/cloide/server/module/middleware/MiddlewareChannel.java`
- `server/src/main/resources/db/migration/V104__project_connection_auth_checks.sql`
- `agent/internal/middleware/auth.go`
- `agent/internal/middleware/executor.go`
- `agent/cmd/cloide-agent/middleware.go`
- `deploy/middleware/instance.py`
- `docs/openapi/openapi-operations.json`
- `docs/protocol/middleware-ops-v1.md`
