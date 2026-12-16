# Agent 笔记：支持矩阵与发行输入离线守卫

状态：已实现

## 先说结论

支持矩阵负责声明当前受支持的工具链和迁移边界，`verify-governance-inputs.mjs` 负责从真实构建文件反查这份声明，避免文档、依赖登记和候选包清单各自漂移。开发者修改 Java、Spring Boot、Go、Node、直接 Worker 依赖或组包输入时，必须同步相应文档并运行离线校验；失败要修输入，不能只更新一份日志。

这道检查在发行候选工作流的既有验证步骤运行，但不访问网络、数据库或 GitHub Releases，因此只能证明治理输入可复验，不能代替双机升级、干净恢复或签名发布。

## 问题

企业长期维护有多份相互关联的事实：构建文件固定工具链，技术文档承诺支持范围，上游清单负责许可与安装边界，组包程序决定实际发行内容。只靠人工核对时，任何一个依赖或版本变化都可能只改了其中一处；开发者本地路径和本地参考源码也可能误入构建，等到候选包生成后才被发现。

另一方面，兼容窗口和发行验收很容易被离线脚本“证明”。心跳字段可兼容只说明特定协议行为，H2、跨编译或回环夹具并不证明真实 MySQL、Linux PTY、企业 OIDC 和独立故障域。因此治理门禁既要可自动执行，也必须明确能力上限。

## 决策

### 文档声明与构建输入互为索引

`docs/tech-summary/支持矩阵与兼容窗口.md` 是版本和迁移政策的阅读入口；构建文件仍是实际版本参数的来源。校验器直接读取 Spring Boot parent、Java 属性、Go 指令、Node engine 与发行工作流的 Java / Node 配置，再检查矩阵中有对应条目的准确声明，不能只全文搜索裸版本号。

正确做法：升级 Spring Boot 时同批修改 POM、矩阵、受影响回归和上游材料。错误做法：只在历史日志里写新版本，POM 与矩阵仍各自保留旧版本；日志不能充当当前支持声明。

数据库、消息队列和缓存的控制面基线与 `deploy/middleware` 的项目业务实例分别登记。例如控制面 Redis 7 不能被项目实例 Redis 8.10.3 覆盖。Go 指令不被描述成精确补丁锁，Node 的 `>=24.0.0` 也不自动认证未来大版本。

### 离线校验按责任域聚合失败

`verify-governance-inputs.mjs` 仅使用 Node.js 内置模块，提供可导入函数和直接 CLI 两种入口。它一次聚合中文诊断，按必需文档、版本漂移、本地路径 / 参考目录、直接依赖登记和组包守卫分域给出失败原因，CLI 在非零退出时让发行中止。

构建泄露扫描先排除相应语法的注释，再检查常见开发者绝对路径和作为输入出现的 `harness/`、`ide/`。依赖核验只读 Worker 的直接 npm dependencies 和 Java 分析器非测试 Maven dependencies，不扩散成所有 Java / Go 传递依赖的完整 SBOM。

组包守卫核验必需治理路径确实位于 `source_files` 清单，并核验打包循环会阻断 `.env` 与 `.pem` / `.key` 文件。这里核对的是当前脚本已有的文件名和后缀规则，不宣称存在通用秘密内容扫描。

### 反例与真实验收分开

测试使用 `node:test` 在 OS 临时目录建立最小仓库正例和逐类反例。缺文档、改版本、写本机路径、删依赖登记或删打包守卫必须得到能定位原因的中文诊断；注释里的示例不得误报。临时目录由测试拥有并清理，不联网、不启动子进程、不依赖个人路径或机器速度。

矩阵继续把测试分为本地 / CI、门控 MySQL、平台跳过和真实环境四层。脚本成功时，只说明本轮离线输入通过；真实升级、双实例故障接管、企业 IdP 和 GitHub Releases 仍需要相应运行记录。

## 考虑过的备选方案

### 只靠维护者在发行前人工核对

不增加代码，但重复项目多、失败晚，而且脚本化发行无法在中止前拿到完整诊断。自写一个窄范围内置模块校验器更符合当前零新增依赖约束。

### 引入完整 XML、YAML 和 SBOM 工具

通用解析器与依赖图工具能覆盖更多语法，但会新增安装与维护成本，也会让简单一致性门禁承担起不确定的运行时证明。本轮只对已知构建形态做明确解析和失败提示；超出这些形态的输入应失败并要求评审，而不是默认通过。

### 让脚本访问目标环境自动探测并认证版本

运行时探测需要凭据、网络和更多安全边界，还会把只读治理校验变成真实环境写操作风险。本轮拒绝把两者混在一起；现场探测和恢复 / 故障演练留在参数化运维手册及其实际验收记录中。

## 后果

- 收益：支持矩阵、直接依赖登记、路径泄露和候选包治理输入有同一条离线门禁；测试可以用纯 Node 在任何开发机和发行 CI 确定性复现。
- 代价：文本解析针对仓库当前格式，不是任意 Maven / YAML 的通用实现；Maven / Go 传递依赖、所有秘密格式和目标运行时版本仍需其他 SBOM、许可审计和现场核验。
- 约束：开发者不得为避开守卫而把本地路径移进字符串拼接，也不得删反例来让脚本通过。新规则必须同时带正例与证明其会失败的反例。

## 验证

```sh
node scripts/release/verify-governance-inputs.mjs
node --test scripts/release/verify-governance-inputs.test.mjs
node scripts/check-openapi.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

本轮实际命令、结果和未验证边界见[开发日志](../../../../docs/logs/20261216-工程治理支持矩阵与发行输入校验.md)。

## 适用范围

- `scripts/release/verify-governance-inputs.mjs`
- `scripts/release/verify-governance-inputs.test.mjs`
- `scripts/release/build-kit.py`
- `.github/workflows/release-candidate.yml`
- `server/pom.xml`
- `agent/go.mod`
- `worker/package.json`
- `worker/java-analysis/pom.xml`
- `docs/tech-summary/支持矩阵与兼容窗口.md`
- `docs/tech-summary/upstream-components.md`
- `docs/ops-manual/双机联调与环境核验手册.md`
- `CONTRIBUTING.md`
- `SECURITY.md`
