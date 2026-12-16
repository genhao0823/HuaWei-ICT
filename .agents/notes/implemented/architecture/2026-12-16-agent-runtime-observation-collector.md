# Agent 笔记：Go Agent 应用运行观测的节点信任边界

状态：已实现

## 先说结论

应用运行观测由 `agent/internal/observation` 独立采集和上报，只有显式配置干净绝对路径的清单才启动；未配置时不会改变既有指标与 WebSocket 链路。节点只读取本地普通文件或字面回环地址，日志先脱敏再进入内存队列，重试复用完整原观测而不重新采集；上报不经过环境代理或重定向。开发者新增采集源或失败处理时必须在同一个包内维持这些边界，不能用“方便联调”为由放开远程 URL、原文日志、代理转交令牌或重新生成观测号。

## 问题

服务端已有节点观测接口和 `observationId` 幂等约束，但只有接口并不能把企业应用的错误率、消息积压和节点日志持续变成诊断事实。新增节点采集会引入三类风险：配置把节点变成访问任意内网的 HTTP 客户端，日志在离站前泄露密钥，或永久业务错误堵住后续所有观测。

指标上报已有持久 FIFO，但主机指标与节点日志的敏感性、采集方式和幂等键不同。直接复用指标上报路径会把日志正文混入既有主机指标协议，也会改变该协议的存储和重放语义。

## 决策

### 1. 启动与配置放在主程序边缘，采集细节不侵入主机指标

`agent/internal/config` 只负责 `CLOIDE_OBSERVATION_MANIFEST` 和 `CLOIDE_OBSERVATION_INTERVAL_SECONDS` 的解析与范围校验。`agent/cmd/cloide-agent/observations.go` 加载清单、创建独立可取消上下文并在主循环结束时等待退出；清单错误在连接前 fail-fast。运行期采集和发送失败只记日志，不能向 `runWithDependencies` 返回致命错误。

显式间隔环境变量优先于清单 `interval_seconds`，清单未配置时使用 30 秒。不要把观测采集塞进 `internal/collector` 的主机指标快照，也不要让观测 goroutine 独立存活于主上下文之外。

### 2. 数据源只允许本地文件与字面回环 HTTP

`manifest.go` 在启动时拒绝未知字段、空目标、非法服务名、非整数积压路径、非干净绝对路径及非 `127.0.0.1` / `::1` / `localhost` 的 HTTP 主机。所有文件都在同一已打开 fd 上校验普通文件；Linux 非阻塞打开，FIFO 不能让清单加载或主上下文退出永久等待。回环客户端不经过代理、不跟随重定向，并在拨号时再次限制目标；`localhost` 固定拨 IPv4 回环，避免 hosts 解析把已检查主机名换成其他地址。

- 正确做法：`"http_url":"http://127.0.0.1:19090/metrics"` 配合 3 秒超时和 256 KiB 响应上限。
- 错误做法：先允许 `localhost.example`，或先允许回环 URL 再自动跟随它返回的 302；这两种写法都会绕过首跳检查。

JSON 数值用十进制系数而非 `float64` 验证，错误率最多六位小数，计数计算以整数余数四舍五入到四位小数。节点日志按 offset、文件身份、上次 EOF 前的 64 字节内容锚点和未完成行增量读取；同路径换文件、文件缩短或内容锚点变化后重置，单次读取保留最新有界字节。内容锚点用于识别“两轮之间截断后重新写长”，不要仅凭同 inode 且 size 未变小就沿用旧 offset，否则会漏掉新日志前缀。

### 3. 脱敏是入队前置条件，不是发送时附加动作

`redact.go` 对匹配日志片段先折叠完整或未闭合的 PEM 私钥块，再覆盖 Bearer、常见键值及带引号 JSON 密钥、URL userinfo、UUID 和 40 位提交 SHA，最后才截断。JSON 形式支持带转义的引号值，不能要求服务端既有 `key=value` 正则可以兜住 `{"password":"..."}`。截断保留最新尾部，按完整 rune 切片，并同时满足 rune 上限与服务端 Java UTF-16 长度上限，避免截出非法 UTF-8 或 emoji 在服务端超长。

- 正确做法：`password=hunter2` 以 `password=[secret]` 进入队列，队列、请求与日志告警都不再接触 `hunter2`。
- 正确做法：`ERROR {"password":"hunter2"}` 在节点变为 `ERROR {"password":"[secret]"}`，不把 JSON 引号格式当作脱敏规则的例外。
- 错误做法：先截取最后 2000 个字符再查找口令；键名可能已被切掉而尾部仍保留秘密值。

### 4. 一条观测的内容一旦生成就不可变，暂时失败按批保留

采集成功后使用 `crypto/rand` 生成 UUIDv4 和固定 UTC `observedAt`，数值或脱敏文本一起进入 FIFO。上报最多 50 条一批；成功 `code==0` 才移除，`400/403/409` 只丢当前永久拒绝批并继续后续批次，其余失败保留当前队头。后台重试使用 1 秒起步、2 倍增长、5 分钟封顶的退避，等待期间新采集仍受内存队列容量约束。

容量超限淘汰最旧条目并只记录数量。WARN 只包含状态码和批次大小，不输出 token、请求正文或节点日志；成功或永久失败移除队列值后清掉底层切片多余引用。上报 Transport 不使用 `ProxyFromEnvironment`，也不自动跟跳，`X-Agent-Token` 只发给配置的中控 Origin。开发者不能在网络重试时再次调用采集器来“刷新”旧观测，否则服务端会把同号异参判为 409，也无法满足幂等重放。

### 正确做法

新增一种本机指标来源时，先在清单校验中限定文件或字面回环地址，再让采集器返回独立 `Observation`；队列与上报器无需知道具体应用。新增日志规则时，在 `Redact` 的最后截断之前替换秘密，并补充含中文、非 BMP 字符和 tail 截断的回归测试。

### 不要这样做

- 把应用观测挂到已有主机指标或 WebSocket 消息处理上：一处应用故障就可能拖住主链路。
- 把任意 4xx 都当成暂时错误永久重试：毒丸批次会占住队头；也不要把 401 或 429 当成永久配置错误静默删除。
- 将待发日志写入指标持久 FIFO 或普通结构化日志：前者混淆协议，后者会绕开脱敏边界。
- 把 FIFO 当指标文件，或让标准 HTTP Transport 继承环境代理：前者可能卡住主流程退出，后者会把 `X-Agent-Token` 交给非预期中间人。

## 考虑过的备选方案

### 直接复用主机指标采集器与持久指标 FIFO

这样看似能少写一个缓冲器，并能在进程崩溃后恢复，但它会把 `node_log` 正文带入主机指标存储和 WebSocket 协议，且现有指标重放没有服务端 `observationId` 契约。最终采用独立内存 FIFO；代价是 Agent 重启会丢失尚未发送的观测，下一轮只产生新快照，不宣称已持久化恢复。

### 允许管理员配置任意 URL，仅依赖 DNS 检查结果

这能覆盖远程应用指标，却让节点承担完整的 SSRF 防护，包括 DNS 检查与实际拨号之间的竞争、重定向链、代理和各类特殊地址。首版只需要节点本地 sidecar 或文件出口，故拒绝所有非字面回环主机，并禁止重定向；远程采集须另立受控出口设计。

### 遇到任何非 2xx 都永久保留或永久丢弃

全部保留会让400参数错误永久堵队列，全部丢弃又会把 401 的短暂认证状态、429限流和 5xx 故障变成证据缺口。当前只把明确永久业务错误丢批，其余失败沿用原观测退避重试。

### 每行日志生成一条观测并无限保留完整原文

逐行上报会放大请求数量，完整原文则扩大敏感信息和存储窗口。当前每个目标每轮最多产生一条有界日志摘录，保留命中的新行并按规则脱敏；它是诊断线索，不是完整日志归档。

## 后果

- 收益：未配置部署没有新增后台工作；同一应用源故障不拖住主机采集；回环限制、前置脱敏和原观测重放都有可独立复验的边界。
- 代价：内存队列在 Agent 崩溃或重启后不恢复；每个目标每轮日志会合并和截断，不代替日志系统；跨重启 offset 不持久化，重启后从新文件有界尾部重新采集。
- 边界：回环 `httptest` 和本地临时文件只证明实现契约，不证明真实 Linux 节点、真实节点令牌、项目环境分配、长时间断网与日志驱动已经通过双机演练。
- 需要重新评估的触发条件：要求崩溃后零丢失、跨远程应用抓取、逐行完整归档或动态热加载清单时，应另行设计持久化、受控出口或清单代次，不能在现有上限上静默放开。

## 验证

在 `agent/` 运行聚焦与全量检查：

```sh
go test -v ./internal/observation/... ./internal/config/...
go test ./...
go vet ./...
```

测试覆盖合法/非法清单、非回环 URL 拒绝、键值与 JSON 密钥和 PEM 脱敏、中文与 emoji 截断、文件及回环 HTTP 数值、日志增量/截断/两轮间 copytruncate/轮转、请求字段、50 条拆批、同体幂等重试、毒丸丢批、容量淘汰、302 不跟跳及环境代理禁用。Linux FIFO 非阻塞拒绝用例有独立构建标签；真实双机端到端演练未执行，不列入已通过范围。

2026-12-16 在 Windows 本机使用 Go 1.27（模块目标仍为 Go 1.23）实际运行上述三条命令均通过。全量测试以本机已有 Python 3.13 的临时 `python3` 适配命令支持既有中间件工具夹具；仓库原有的 Windows `TestExecutorAuthCheckRunsInstanceTool` 跳过项不冒充 Linux 验证。

受 Windows 宿主和 WSL 权限限制，Linux FIFO 用例使用 `GOOS=linux GOARCH=amd64 go test -c ./internal/observation` 实际编译、以同目标 `go vet ./internal/observation` 检查，但产生的 Linux 测试二进制未执行；不得把这项交叉编译写成 Linux 运行通过。

仓库级检查：

```sh
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
node scripts/check-openapi.mjs
git diff --check
```

结果：65 篇 active 决策笔记通过、404 篇文档链接与路径引用通过、20/20 份 OpenAPI 契约通过，`git diff --check` 无输出。`agent/go.mod` 与 `agent/go.sum` 哈希未变化。

开发记录见[开发计划](../../../../docs/plans/20261216-Go-Agent应用运行观测采集与上报.md)与[开发日志](../../../../docs/logs/20261216-Go-Agent应用运行观测采集与上报.md)。

## 适用范围

- `agent/internal/observation/`
- `agent/internal/config/config.go`
- `agent/cmd/cloide-agent/observations.go`
- `agent/cmd/cloide-agent/main.go`
- `agent/README.md`
- `agent/config/agent.example.yml`
- `docs/plans/20261112-M3B-中间件与日常运维.md`
