# Agent 笔记：连接检查支持域名

状态：已实现

## 先说结论

备份回执里的 `listenHost` 现在既可以是内网/回环 IPv4，也可以是 DNS 主机名。中控和 Agent 的语法校验都不做解析；发布节点收到 `link.check` 后解析主机名一次，要求所有解析结果都在回环或内网地址范围内，再直接连接解析到的 IP。任一解析结果在公网就整次不拨并回报 `address rejected`。

## 问题

此前实例 compose.json 只接受 IPv4 监听地址，企业内网依赖常用 DNS 名（例如 `orders-db.internal` 或 Compose 服务名），备份回执会被中控以 409 拒绝，连接检查也无法用于这类依赖。但直接在中控解析或在节点上边解析边连接都不安全：中控没有企业内网 DNS，节点二次解析可能被 DNS rebinding 换到公网地址。

## 决策

- 中控 `ListenEndpoint` 只做语法校验：IPv4 必须属于回环或 RFC1918；域名按 DNS 标签规则检查（总长 ≤253、标签 1–63、字母数字和内部连字符、至少含一个字母），拒绝字面 IPv6、纯数字点分和带空格的输入。中控不解析 DNS，不在请求路径里阻塞。
- `MiddlewareEvidence` 沿用 `ListenEndpoint.read`，所以备份回执可以带主机名；`V97__connection_check_dns_hostname.sql` 把 `project_connection_checks.listen_host` 从 `VARCHAR(64)` 放宽到 `VARCHAR(253)`，历史行不改。
- Agent `link.Allowed` 先做同样的语法校验，不解析；`Probe` 在 3 秒总超时内调用系统解析器一次，拿到全部 `IPAddr`，若为空或任一地址不属于 loopback/private（排除 unspecified、multicast、link-local）就返回 `address rejected`，不发任何连接。
- 全部解析结果通过后，按解析到的 IP 直接 `DialContext`；第一个可连即成功，失败才尝试下一个。这样不会因为再次解析被换到公网。解析失败返回截断的单行 `resolve failed: ...`，失败原因只保留 64 字符。
- IPv4 字面量仍受原有回环/内网限制；由域名解析出的 IPv6 回环或私有地址允许拨，字面 IPv6 仍被 `Allowed` 拒绝，保持与中控证据格式一致。
- `detail` 经 `clip` 折叠空白和截断，满足服务端 64 字符、无换行的回执约束。

## 考虑过的备选方案

- 在中控解析后把 IP 冻结进检查记录：中控不保证有企业内网 DNS，且解析后保存会让备份与实际拨测漂移。
- Agent 直接把主机名交给 `net.Dial`：会再次解析，给 DNS rebinding 留窗口；因此必须解析一次并直接连接解析结果。
- 允许任意主机名、不检查解析结果：域名可能指向公网，违背原有“只拨内网/回环”边界。
- 拒绝所有域名，让企业只能用 IP：企业内网服务发现和轮换 IP 时会失效，且这是 M3B 已明确记录的缺口。
- 允许单个解析结果含公网时只拨内网那个：同一名称可被解析到多地址，含义不明；全量拒绝更可预测。

## 后果

- 备份回执可以为已有依赖提供主机名，检查派发仍使用原节点与固定 `link.check` 帧，不需要新接口；已有 IPv4 行为不变。
- 节点上的系统 DNS 配置决定域名解析结果；企业需在节点侧配置内部 DNS。域名解析到公网时检查会失败而不是误拨。
- 没有做应用级登录，也没有对真实中间件端口/企业私有域名做实测。

## 验证

在 `agent/` 运行主机名相关的 `internal/link`、`internal/middleware` 用例和 `go vet ./...` 通过；本机 Windows 上其余 middleware 执行器用例依赖 `python3` 与 POSIX 路径，未作为通过项。在 `server/` 用 JDK 21 运行 `ListenEndpointTests`、`OperationsTests`、`ReleaseServiceTests`、`MiddlewarePostgresTests`（52 项）及全量测试（1279 项）；隔离 MySQL 8.4 上执行 V1–V97 共 97 条迁移并验证 `listen_host` 列宽 253 与唯一约束（中间件用例 19 项）；`node scripts/check-openapi.mjs` 校验契约。详见[开发日志](../../../../docs/logs/20261215-连接检查支持域名.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/middleware/ListenEndpoint.java`
- `server/src/main/resources/db/migration/V97__connection_check_dns_hostname.sql`
- `agent/internal/link/probe.go`
- `docs/protocol/middleware-ops-v1.md`
- `docs/openapi/openapi-operations.json`
