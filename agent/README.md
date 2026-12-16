# cloide-shell agent

Go 1.23 采集 Agent：gopsutil 指标采集、WebSocket 上报 `/ws/agent`、离线 FIFO 缓冲、
心跳/重连、可选应用运行观测、Linux PTY 终端与受限命令执行（默认关闭）。

## 目录

```text
cmd/cloide-agent/                  # 生产入口
cmd/terminal-integration/          # Linux PTY 联调工具（开发用）
cmd/terminal-flow-control-integration/
internal/{collector,observation,reporter,metricbuffer,wsclient,terminal,command,config}/
config/agent.example.yml
```

## 构建与测试

```bash
go vet ./...
go test ./...
go build -o bin/cloide-agent ./cmd/cloide-agent
```

## 配置

全部通过环境变量注入（`config/agent.example.yml` 仅为示例）：

| 变量 | 说明 |
|---|---|
| `CLOIDE_BACKEND_URL` | 后端 WebSocket，生产必须 `wss://` |
| `CLOIDE_SERVER_ID` | 后端服务器记录 ID |
| `CLOIDE_AGENT_TOKEN` | 一次性发放的 Agent Token |
| `CLOIDE_METRICS_BUFFER_PATH` | 离线缓冲路径，默认 `/var/lib/cloide/metrics-buffer.json` |
| `CLOIDE_OBSERVATION_MANIFEST` | 应用观测清单的干净绝对路径；默认空，功能完全关闭 |
| `CLOIDE_OBSERVATION_INTERVAL_SECONDS` | 应用观测采集间隔，默认 `30`，范围 `5..3600`；显式设置时覆盖清单值 |
| `CLOIDE_TERMINAL_ENABLED` / `CLOIDE_COMMAND_ENABLED` | PTY 终端/命令域，默认 `false`（仅 Linux） |

## 应用运行观测（默认关闭）

设置 `CLOIDE_OBSERVATION_MANIFEST=/var/lib/cloide/observations.json` 后，Agent 才会加载独立清单，向
`POST {httpOrigin(CLOIDE_BACKEND_URL)}/api/release-agent/observations?serverId={serverId}` 上报
`error_rate`、`backlog` 和 `node_log`。认证复用 `X-Agent-Token`，不读取仓库测试清单，也不新增后端地址。
清单无法加载或校验失败时按配置错误退出；运行期单个采集源或一次上报失败只记录告警，不影响指标、心跳、
终端和作业主链路。未设置该环境变量时不会启动观测 goroutine。

清单示例（实际文件使用 JSON，不是上方的 YAML 字段参考文件）：

```json
{
  "interval_seconds": 30,
  "max_buffered_items": 200,
  "targets": [
    {
      "project_id": 1,
      "environment": "prod",
      "service": "orders-api",
      "error_rate": {
        "http_url": "http://127.0.0.1:19090/metrics",
        "json_field": "http.error_rate_percent"
      },
      "backlog": {
        "file": "/var/lib/orders-api/queue-metrics.json",
        "json_field": "queue.backlog"
      },
      "node_log": {
        "log_path": "/var/log/orders-api/application.log",
        "filter_regex": "ERROR|FATAL|PANIC|Exception",
        "max_chars": 2000
      }
    }
  ]
}
```

- `interval_seconds` 可省略，默认 `30`；`max_buffered_items` 默认 `200`，范围 `50..5000`。
  配置优先级为显式环境变量、清单值、默认 30 秒。缓冲满时淘汰最旧观测；队列只在内存中，
  Agent 重启后未发送条目不恢复。
- `error_rate` 和 `backlog` 必须且只能配置一个 `file` / `http_url` 来源。`file` 与
  `log_path` 均为干净绝对路径，打开后必须是普通文件；Linux 以非阻塞方式拒绝 FIFO 等特殊文件。
  HTTP(S) 主机只允许 `127.0.0.1`、`::1`、`localhost`，
  禁止 URL userinfo、重定向和代理，采集超时 3 秒、响应上限 256 KiB，不会访问远程应用。
- `json_field` 支持点路径。错误率可直接读取 `[0,100]` 且最多 6 位小数的数值；也可令该项为空，
  从根对象的 `error_count` / `total_count` 计算，或令其指向包含这两个字段的对象，结果四舍五入到最多
  4 位小数。`backlog` 必须指向 `[0,1000000000]` 的整数。
- `node_log` 默认匹配 `ERROR|FATAL|PANIC|Exception`，可由 `filter_regex` 覆盖。Agent 记住 offset、
  文件身份、EOF 内容锚点和未完成行，处理普通截断、两轮间 copytruncate 重新写长与轮转；
  每轮合并本目标新匹配行，先脱敏常见键值及带引号 JSON 密钥、PEM 私钥等，再在完整 UTF-8 rune 边界
  保留最新尾部内容。`max_chars` 默认 `2000`、最大 `4000`，同时受 rune 数与服务端 UTF-16 长度约束。
  待上报观测每批最多 50 条，`400/403/409` 丢弃当前毒丸批次，网络异常、`401/429/5xx` 保留原 ID、
  时间和内容，按最长 5 分钟的指数退避重试。上报禁用自动重定向与环境代理，
  `X-Agent-Token` 只发送给显式配置的中控 Origin。

开发与验证边界见[应用运行观测采集与上报计划](../docs/plans/20261216-Go-Agent应用运行观测采集与上报.md)。

## 安装

生产用 systemd：`deploy/agent/install-agent.sh`。脚本强制要求
`AGENT_BASE_URL`（例如 `https://SERVER_IP_OR_DOMAIN`），不再内置任何默认域名。

## 文档

可选的开发节点支持受控仓库测试、断线重放及持久结果，通过 `CLOIDE_JOB_MANIFEST` 指定仓库与隔离工具链。配置与回归步骤见[节点作业协议](../docs/protocol/node-jobs-v1.md)。

- WS 协议：`docs/protocol/websocket-protocol.md`
- 命令协议：`docs/protocol/command-protocol-v1.md`
- 部署：`docs/ops-manual/Go-Agent 部署使用手册.md`
