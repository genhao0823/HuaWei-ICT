# cloide-shell 数据库设计

> 权威 DDL 是 `server/src/main/resources/db/migration/` 下的 Flyway 脚本。
> 本文按表用途、关键约束与保留策略整理，不替代迁移脚本。

## 1. 约定

- MySQL 8.4（本地）/ 华为云 RDS MySQL 8.0（云上）；`InnoDB`、`utf8mb4`、`utf8mb4_unicode_ci`。
- 表名/字段名小写下划线；索引 `idx_表_字段`，唯一索引 `uk_表_字段`。
- 主键 `BIGINT UNSIGNED AUTO_INCREMENT`；时间列用 `DATETIME`，不用 `TIMESTAMP`。
- 布尔用 `TINYINT(1)`；枚举用 `VARCHAR(20)` 或 `TINYINT`，不用 `ENUM`。
- 不使用外键，关联由应用层维护；查询禁止 `SELECT *`，参数化执行。
- 每个字段必须有 `COMMENT`。**迁移期例外**：V1–V37 为旧项目已执行脚本，部分字段
  缺 `COMMENT`，本轮不改历史脚本，只对新增 V38+ 执行该规范。

## 2. 表分组

| 域 | 表 | 用途 |
|---|---|---|
| 身份 | `users` | 用户账号、密码哈希、角色（admin/user）、审核状态（pending/approved/rejected） |
| 身份 | `auth_bootstrap_state` | 首管理员初始化状态、一次性令牌密文与消费状态 |
| 服务器 | `servers` | 服务器资产、SSH 地址/端口/凭据密文、主机指纹、Agent 标识、软删除 |
| 服务器 | `ssh_test_history` | SSH 连接测试结果与耗时，用于详情页历史 |
| 服务器 | `ssh_sessions` | 历史 SSH 会话表（当前代码未使用；终端以 `terminal_sessions` 为准） |
| 指标 | `metrics` | 固定宽表指标（CPU/内存/磁盘/网络/负载等） |
| 指标 | `metrics_ingestions` | 指标消息幂等记录，拒绝重复/乱序消息 |
| 告警 | `alert_rules` | 告警规则（指标、操作符、阈值、等级、通知渠道），软删除 |
| 告警 | `alert_records` | 告警触发/恢复记录，按服务器/状态/时间窗口查询 |
| 告警 | `alert_states` | 规则 × 服务器当前状态机，防重复触发 |
| 告警 | `alert_notifications` | 每个通知渠道的投递记录、冻结通知类型（triggered/resolved）与重试状态 |
| 可靠消息 | `message_outbox` | 事务内事件（指标/告警），发布状态与重试 |
| 可靠消息 | `message_consume_records` | 消费幂等记录（consumer + event_id） |
| 终端 | `terminal_sessions` | 终端会话生命周期、用户与 open message 关联 |
| 命令 | `commands` | 历史命令记录表（V4）；当前命令域以 `ai_command_runs` 为准 |
| AI | `ai_diagnostic_runs` | 只读诊断运行记录、模型、状态、错误码、耗时 |
| AI | `ai_qa_runs` | 运维问答运行与审计 |
| AI | `ai_health_reports` | 每日健康报告（摘要/关注点/limitations/事实快照） |
| AI | `ai_alert_explanations` | 单条告警的 AI 解释回看 |
| AI | `ai_command_runs` | 命令域执行记录（模板、参数、审批、结果、审计） |
| AI | `ai_command_auto_approval_policies` | 自动审批策略与观察期配置 |
| AI | `ai_user_provider_configs` | 用户级 AI Provider 配置（endpoint/model/key 密文） |

## 企业工程模块的新增迁移

| 版本 | 表 | 恢复与归属 |
|---|---|---|
| V38 | projects、project_members、project_environments、project_nodes | 项目成员与节点的独占环境分配，升级时保留历史节点 |
| V39 | project_runs、project_run_logs | 以用户请求幂等键去重，以作业号和日志序号恢复查询 |
| V40 | node_enrollment_tickets | 十分钟有效的一次性邀请，仅存 SHA-256 摘要，兑换与发放节点身份同事务提交 |
| V41 | workspaces、workspace_credentials | 身份票据绑定工作区和访问者，服务端重新检查归属 |
| V42 | project_artifacts、release_targets、project_releases、release_events | 制品引用、服务代次、节点回执和发布审计；恢复时另需校验制品文件 |
| V43 | project_coding_tasks、project_coding_events、project_coding_decisions | 项目编码任务、按序号续读的事件和批准决定 |
| V44 | GitHub 仓库绑定、编码任务 PR、webhook 记录 | 仓库 ID 和交付事件用于去重 |
| V45 | OIDC 身份映射及授权状态 | 以固定发行方与主体映射本地账号 |
| V46 | 工作区运行意图与节点观察 | 睡眠、唤醒与过期观察按代次处理 |
| V47 | node_connection_owners | 同一节点最新认证连接的实例与会话归属 |
| V48 | node_job_capabilities | 最近资源快照、工具链与按项目登记的仓库 |
| V49 | 项目告警归属与处置 | 保留发生时的项目，关联后续发布或编码任务 |
| V50 | project_artifacts.source_node_id | 标识实际构建并上传的节点，人工上传为空 |
| V51 | project_repository_bindings、repository_source_policies、source_snapshots、repository_idempotent_requests | 绑定代次历史（解绑软删、重绑递增）、按仓库的来源策略、不可变提交快照与请求幂等账本 |
| V52 | project_runs 扫描索引 | 超时作业巡检按状态与时间取行 |
| V53 | source_syncs、source_sync_grants | 节点源码同步状态与短期下载授权（仅存摘要），撤权时取消未终态同步 |
| V54–V56 | project_runs、project_coding_tasks、workspaces 的快照列与 workspace_baseline_requests | 作业、编码任务与工作区引用同一快照；历史行为空，不回填 |
| V57 | project_middleware_instances、project_middleware_operations | 中间件备份/恢复操作账本，丢回执按原操作 ID 对账 |
| V58 | project_merge_build_policies、project_merge_runs | 合并后重测策略历史与按 PR、代次、策略版本唯一的合并运行 |
| V59 | project_repository_bindings 的入口来源列 | 每个绑定代次记模板新建或导入、模板全名与创建幂等键；V59 前的代次为空 |
| V60 | project_acceptance_records | 需求级企业签收：以合并运行为锚点，签收时冻结证据 JSON 与 SHA-256，之后不可改 |
| V61 | project_model_gateways / leases / calls | B1 项目编码模型网关、任务租约与调用账本。API Key 仅存项目维度密文 |
| V62 | project_model_gateways / project_model_leases（加列） | 每百万 token 输入/输出单价与币种；租约签发时冻结，费用按租约冻结单价汇总 |
| V63 | project_merge_runs（加列与索引） | 中控对账：确认 SHA/准备同步的尝试次数、下次对账时间、自动登记的 A2 同步；`(status, next_attempt_at)` 索引；状态新增 `syncing` |
| V68 | project_artifacts.source_arch | 节点登记制品时冻结当时上报的架构；人工上传和未上报为空，不按节点后来的报告回填 |
| V69 | release_holds | 按项目、环境、服务暂停新的发布和回滚；没有行表示未暂停。已排队的发布仍可认领 |
| V70 | project_releases.migration_phase | 发布声明的库结构步骤：none、expand 或 contract。历史行和未声明的发布为 none。中控不据此执行 SQL |
| V71 | service_config_versions、service_config_entries、service_config_secret_refs、service_config_heads、project_releases.config_version_id | 环境配置版本只存非密钥项和密钥引用名。发布冻结当时的版本，未声明为空 |
| V72 | project_run_steps | 作业已经到达中控的开始和外部效果。进度在日志，终态在 project_runs。一个作业最多 32 步 |
| V73 | project_run_events | 作业状态变更。与 project_runs 的同一次写入一起提交。说明只放取消原因 |
| V74 | project_runs.action_version / parameter_digest / deadline_at | 创建时冻结协议版本、参数摘要和截止时间。迁移前的作业摘要为空、截止时间为空，仍按创建时间加 30 分钟 |
| V75 | node_dispatch_leases | 节点派发租约。持有者才能发出或重发该节点的作业，30 秒后其它中控实例可以接管 |
| V76 | project_runs.environment | 创建时冻结的项目环境。同一环境同时只派发一笔未终态作业；迁移前的空值不参与 |
| V77 | middleware_upgrade_checks | 中间件升级前检查。记下当时的成功备份、同归档的成功恢复和镜像。不启动升级 |
| V78 | project_service_dependencies | 同一环境下，已有发布目标的服务依赖哪一个已登记中间件。不表示连接已经测通 |
| V79 | project_connection_checks | 发布节点对备份回执里冻结的监听地址做 TCP 检查。地址和结果都不由调用方填写 |
| V85 | project_artifacts.source_toolchains | 节点登记制品时冻结当时上报的工具链标签。人工上传、未上报和损坏的报告为空，不按节点后来的报告回填 |
| V86 | release_authorizations | 生产新发布的授权。绑定制件、节点、配置版本、迁移声明和链接。过期后不能再开新代次。回滚不消费这份记录 |
| V87 | server_drains | 节点排空。进行中的发布和作业可以结束，新的不再开始 |
| V88 | project_job_quotas | 项目环境的未终态作业配额。没有这一行时用平台默认上限，负责人可以按环境设置 |
| V89 | project_artifact_retentions、project_artifacts.sha256 索引 | 项目制品保留策略。只清理超过天数且未被发布、生产授权或签收证据引用的制品；没有策略行不清理 |
| V90 | oidc_group_role_mappings、oidc_granted_memberships | 企业 OIDC 目录组到项目 viewer/developer 的映射，以及由组映射写入的项目成员关系。组名和发行方按字节精确匹配 |
| V91 | project_member_audit | 项目成员授权变更审计。人工设置/撤销与 OIDC 组同步都只追加，记录发起人、来源、前后角色和组名；负责人/管理员按项目和成员游标读取 |
| V92 | project_run_log_retentions | 项目作业日志保留策略。只清理过期终态作业的分段日志，签收账本锚定的合并运行日志永久保护；没有策略不清理 |
| V93 | project_deployment_manifests | 项目部署清单确认版本。按项目和版本唯一保存校验后的规范化 cloide.dev/v1alpha1 JSON、摘要、确认人和幂等请求号 |
| V94 | project_coding_tasks.approval_requested_at / approval_expires_at | 编码任务待决变更审批的请求与截止时间。有效期内可批准，超时后自动拒绝并让节点继续；历史行为空值 |
| V95 | server_upgrade_rollouts、server_upgrade_rollout_nodes | 节点滚动升级批次。按顺序逐台排空、检查在途工作、管理员确认后解除排空并切到下一台；可取消未完成节点 |
| V96 | project_model_gateway_key_rotations | 项目模型网关 API Key 轮换审计。只记录前后版本、新密钥摘要和末四位掩码，不保存明文或密文 |
| V97 | project_connection_checks.listen_host | 连接检查监听地址放宽到最长 253 字符，允许备份回执上报 DNS 主机名；节点拨测时解析并要求全部结果在回环或内网 |
| V98 | github_app_credential_checks | GitHub App 凭据核验记录。只保存私钥推导的公钥 SPKI SHA-256 指纹与可用 webhook 秘密来源标记；不保存私钥、密钥或摘要 |
| V99 | servers.agent_version | 最近一次合法心跳上报的 Agent 构建版本；历史行为空，滚动升级指定目标版本时用于核对节点实际版本 |
| V100 | project_connection_checks 索引 | 新增 `(status, created_at, check_id)` 索引，支持恢复账本读取尚未收敛的连接检查 |
| V101 | project_runtime_observations、project_alert_diagnoses.runtime_excerpt | 节点令牌上报的应用错误率、消息积压与脱敏节点日志；诊断草案冻结同一节点告警前 30 分钟内的摘录 |
| V102 | database_credential_rotations | 平台数据库凭据从密码文件热重载的只追加记录。只保存重载号、发起人、密码是否变化和时间，不保存密码、摘要或文件路径 |
| V103 | artifact_digest_locks | 制品摘要跨进程上传/清理租约。按 SHA-256 主键保存持有者和 UTC 到期时间，释放后删除，过期可接管 |
| V104 | project_connection_auth_checks | 中间件节点验证依赖实例应用账号的检查记录。按 `(project_id, actor_id, request_id)` 幂等，保存检查节点/实例/类型、排队到终态、可空认证结果与有界失败说明；不保存凭据 |
| V105 | project_connection_auth_checks 索引 | 新增 `(status, created_at, check_id)` 索引，支持恢复账本读取尚未收敛的应用账号认证检查 |
| V106 | agent_token_audit_events | Agent Token 注册/轮换/撤销的只追加审计。只记录节点、动作、操作者和 UTC 时间，不保存 Token、摘要或宽限截止 |
| V107 | cluster_instances | 每中控 JVM 的实例登记与心跳：实例 UUID、启动/心跳/停止 UTC 时间。实例 UUID 与连接归属和派发租约持有者一致，用于多实例故障核对 |
| V108 | cluster_instance_evictions | 管理员清理已停止/心跳过期中控实例遗留连接归属与派发租约的幂等只追加审计，记录删除行数，不保存 Token 或会话 |
| V109 | alert_notifications.event_type | 排程时冻结的通知类型（triggered/resolved），避免告警恢复后重试触发通知错发恢复文案；历史行默认 triggered |
| V110 | credential_key_reencryptions | 企业凭据主密钥多版本轮换的存量重加密只追加审计。按 `(actor_id, request_id)` 幂等，记录目标密钥 ID、四张表重写/已为当前密钥计数与 UTC 时间，不保存密钥、明文凭据或密文原文 |
| V111 | project_coding_tasks.parent_task_id / idx_coding_parent | 编码任务父子关系。顶层任务该列为空，子任务只继承父任务基准并可沿父任务收窄权限；`(project_id, parent_task_id, created_at)` 索引支持按父任务查询直属子任务 |
| V112 | project_release_batches、project_release_batch_targets | 多节点滚动发布批次。按节点顺序逐台复用既有发布链路下发，同一服务同一投递链接同时只允许一个活动批次；任一节点失败、待核实或取消即自动止损或取消，不再向后续节点派发 |
| V113 | project_observation_retentions、idx_project_runtime_observations_retention | 项目运行观测保留策略。配置保留天数后定时按项目与主键游标有界分批清理过期 `project_runtime_observations`；已冻结在 `project_alert_diagnoses.runtime_excerpt` 中的诊断摘录不受影响；没有策略行不清理 |
| V114 | workspace_routes、workspaces.revocation_epoch、cluster_instance_evictions.removed_workspace_routes | 多实例中控的工作区路由归属表、跨实例单调递增撤权代次与失效实例清理的工作区路由删除计数；路由表不保存票据、会话或摘要 |

### 多节点滚动发布批次（V112）

`project_release_batches` 保存批次冻结的制品、迁移声明、配置版本、投递链接与发起人；`project_release_batch_targets` 保存有序目标节点及每台节点已派发的发布 UUID，读取时 `LEFT JOIN project_releases` 实时展示底层发布状态与代次。应用层维护关联，不使用外键。

**project_release_batches**

| 列 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `id` | `CHAR(36)` | 否 | 发布批次 UUID，主键 |
| `request_id` | `CHAR(36)` | 否 | 调用方幂等请求标识 |
| `project_id` | `BIGINT UNSIGNED` | 否 | 所属项目 |
| `environment` | `VARCHAR(20)` | 否 | 目标环境：dev、test 或 prod |
| `service` | `VARCHAR(64)` | 否 | 逻辑服务名 |
| `artifact_id` | `CHAR(36)` | 否 | 本批次统一发布的制品 UUID |
| `migration_phase` | `VARCHAR(16)` | 否 | 迁移阶段声明：none、expand 或 contract |
| `config_version_id` | `CHAR(36)` | 是 | 绑定的环境配置版本 UUID；未绑定为空 |
| `delivery` | `VARCHAR(16)` | 否 | 投递链接：http 或 consumer |
| `status` | `VARCHAR(16)` | 否 | active、completed、halted 或 cancelled |
| `halt_reason` | `VARCHAR(255)` | 是 | 自动止损原因；未止损为空 |
| `requested_by` | `BIGINT UNSIGNED` | 否 | 发起批次的操作人 |
| `created_at` | `DATETIME(6)` | 否 | UTC 创建时间 |
| `finished_at` | `DATETIME(6)` | 是 | UTC 完成、止损或取消时间 |

约束与索引：主键 `(id)`；唯一键 `uk_release_batch_request (project_id, requested_by, request_id)` 保证同一操作人同一请求号幂等；普通索引 `idx_release_batch_scope (project_id, environment, service, status, created_at)` 支持活动批次互斥检查与最近批次查询。

**project_release_batch_targets**

| 列 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `batch_id` | `CHAR(36)` | 否 | 所属发布批次，与 `server_id` 组成主键 |
| `server_id` | `BIGINT UNSIGNED` | 否 | 目标节点 |
| `position` | `INT UNSIGNED` | 否 | 批次内从 1 开始的滚动顺序 |
| `status` | `VARCHAR(16)` | 否 | pending、deploying、healthy、failed、uncertain 或 cancelled |
| `release_id` | `CHAR(36)` | 是 | 已派发给该节点的发布 UUID |
| `started_at` | `DATETIME(6)` | 是 | 派发该节点发布的 UTC 时间 |
| `finished_at` | `DATETIME(6)` | 是 | 该节点健康、失败、待核实或取消的 UTC 时间 |

约束与索引：主键 `(batch_id, server_id)`；唯一键 `uk_release_batch_position (batch_id, position)` 保证批次内顺序唯一；普通索引 `idx_release_batch_release (release_id)` 支持按底层发布反查目标。

### 运行观测保留策略（V113）

`project_observation_retentions` 以 `project_id` 为主键保存项目级保留策略，没有策略行表示不自动清理。清理只删除 `project_runtime_observations` 的过期行，已冻结在 `project_alert_diagnoses.runtime_excerpt` 的诊断摘录不受处理。

**project_observation_retentions**

| 列 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `project_id` | `BIGINT UNSIGNED` | 否 | 所属项目，主键 |
| `retention_days` | `INT` | 否 | 运行观测保留天数（1 到 3650） |
| `updated_by` | `BIGINT UNSIGNED` | 否 | 最近配置该策略的项目负责人或平台管理员 |
| `updated_at` | `DATETIME(6)` | 否 | UTC 最近配置时间 |

约束与索引：主键 `(project_id)`；`project_runtime_observations` 新增普通索引 `idx_project_runtime_observations_retention (project_id, observed_at, id)`，支持按项目和观测时间筛选过期观测并按主键游标分批删除。

### 多实例工作区路由与撤权代次（V114）

`workspace_routes` 以 `workspace_id` 为主键记录每个工作区当前由哪个中控实例持有路由，并保存认领与最近鉴权/续期时间；`workspaces.revocation_epoch` 在停用、休眠、成员撤权或节点解绑时单调递增；`cluster_instance_evictions.removed_workspace_routes` 记录清理失效实例时删除的工作区路由行数。撤销动作先删除 `workspace_credentials` 与 `workspace_routes` 并递增 `revocation_epoch`，另一实例随即无法用旧会话鉴权或继续使用旧路由。

**workspace_routes**

| 列 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `workspace_id` | `CHAR(36)` | 否 | 工作区 UUID，主键 |
| `hostname` | `VARCHAR(253)` | 否 | 工作区独立域名，唯一 |
| `project_id` | `BIGINT UNSIGNED` | 否 | 所属项目 |
| `server_id` | `BIGINT UNSIGNED` | 否 | 目标开发节点 |
| `instance_id` | `CHAR(36)` | 否 | 当前持有该工作区路由的中控实例 UUID |
| `revocation_epoch` | `BIGINT UNSIGNED` | 否 | 建立路由时绑定的工作区撤权代次，默认 0 |
| `routed_at` | `DATETIME(6)` | 否 | UTC 首次认领路由时间 |
| `heartbeat_at` | `DATETIME(6)` | 否 | UTC 最近一次鉴权/路由续期时间 |

约束与索引：主键 `(workspace_id)`；唯一键 `uk_workspace_routes_hostname (hostname)`；普通索引 `idx_workspace_routes_instance (instance_id, workspace_id)` 支持按实例清理与统计路由归属。

## 3. 关键约束与幂等

| 约束 | 表 | 作用 |
|---|---|---|
| `uk_users_username` | `users` | 用户名唯一 |
| `uk_servers_host_delete_token` | `servers` | 同一 host 的软删除令牌唯一，支持重复登记 |
| `uk_servers_agent_id` | `servers` | Agent 标识唯一 |
| `uk_alert_rules_active_signature` | `alert_rules` | 未删除规则签名唯一，防重复规则 |
| `uk_alert_states_rule_server` | `alert_states` | 规则 × 服务器状态唯一 |
| `uk_metrics_ingestions_server_message` | `metrics_ingestions` | 指标消息幂等（server_id + message_id） |
| `uk_outbox_event_id` | `message_outbox` | Outbox 事件唯一 |
| `uk_consume_event` | `message_consume_records` | 消费幂等（consumer + event_id） |
| `uk_terminal_sessions_session` | `terminal_sessions` | 终端会话 ID 唯一 |
| `uk_terminal_sessions_user_open_message` | `terminal_sessions` | 同一用户同一 open message 唯一 |
| `uk_ai_command_runs_execution_id` | `ai_command_runs` | 命令执行 ID 唯一 |
| `uk_ai_health_reports_date` | `ai_health_reports` | 每日报告唯一（同日重生成走 UPSERT） |
| `uk_ai_alert_explanations_record` | `ai_alert_explanations` | 单条告警解释唯一 |
| `uk_ai_user_provider_configs_user` | `ai_user_provider_configs` | 用户级 Provider 配置唯一 |

## 4. 保留与清理

默认值来自 `server/src/main/resources/application.yml`，均可用环境变量覆盖：

| 数据 | 默认保留 | 清理方式 |
|---|---|---|
| `metrics` | 10 天 | 每天 03:00 分批清理 |
| `metrics_ingestions` | 7 天 | 每天 03:00 分批清理 |
| `alert_records` | 90 天 | 每天 03:00 分批清理 |
| `alert_notifications` | 90 天 | 每天 03:00 分批清理 |
| `ssh_test_history` | 90 天 | 每天 03:00 分批清理 |
| AI 审计（诊断/问答/命令/解释） | 30 天 | 每天凌晨分批清理 |
| `terminal_sessions` 过期会话 | 按空闲/最大生命周期 | 每小时清理 |
| `message_outbox` / `message_consume_records` | 按清理配置 | 定时分批清理 |
| `project_artifacts`（仅未被引用的过期制品） | 项目设置的天数，未设置不清理 | 每天 03:15 按摘要锁清理制品行并在无共享引用时删除字节 |
| `project_runtime_observations`（仅已配置项目的过期观测） | 项目设置的天数，未设置不清理 | 每天 03:45 按项目与主键游标分批清理；已冻结在诊断摘录中的文本不受影响 |

> `JWT_SECRET` 与 `AES_GCM_KEY` 必须纳入备份；丢失后 SSH 凭据等密文不可解密。
> 多版本轮换时，`AES_GCM_KEY_ID` 与 `cloide.security.aes-gcm-previous-keys` 中的旧密钥必须保留到管理员完成存量重加密并确认待重加密计数归零，之后才能从运行配置移除旧密钥。

## 5. 迁移与变更规则

- 迁移脚本固定放 `server/src/main/resources/db/migration/`，命名 `V{n}__{描述}.sql`。
- **已执行到任何共享环境的脚本不得修改**，只能新增 V38 及以后版本。
- 新增表/字段遵守第 1 节约定；破坏性变更必须先备份、评审、验证。
- 软删除表（`servers`、`alert_rules`）通过 `deleted` + `delete_token` 保留历史，
  唯一键包含 `delete_token` 以支持重复登记。
- 迁移脚本与实体/Mapper 同步修改；`./mvnw test` 必须通过。

## 6. 代码映射

| 层 | 位置 |
|---|---|
| Flyway DDL | `server/src/main/resources/db/migration/` |
| Mapper XML | `server/src/main/resources/mapper/**` |
| 实体 | `server/src/main/java/cloide/server/module/*/entity/` |
| 数据访问 | `server/src/main/java/cloide/server/module/*/mapper/` |
| 表结构与契约的交叉校验 | `node scripts/check-openapi.mjs`（只校验 REST 路径，不校验表结构） |
