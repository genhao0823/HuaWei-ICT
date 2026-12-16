# Agent 笔记：编码引擎适配与 Java 多模块分析边界

状态：已实现

## 先说结论

编码任务把文件授权、人工审批、串行写入和摘要校验固定留在 `worker/src/task.mjs`，Pi 与 OpenCode 只负责各自的模型会话。`policy.engine` 缺省为 `pi`，并写入任务权限快照；恢复任务不能换引擎，也不能换模型、加文件或提高权限。Java 多模块查询仍在独立 JVM 中执行，Worker 不信任分析器返回的路径或摘要，而是在交付给模型前按实时工作树再次核验。

开发者新增引擎时应实现 `worker/src/engines/adapter.mjs` 的契约，不得在引擎里另写文件写入或审批逻辑。新增 Java 查询字段时，也必须决定哪些内容可以越过 `policy.files` 边界；默认脱敏，不能直接把 PSI 输出透传给模型。

## 问题

原 `task.mjs` 同时处理任务安全边界和 Pi SDK 调用。若第二引擎复制整份实现，审批前后授权、写串行队列或恢复检查很容易出现不同版本，形成绕过白名单和人工确认的路径。引擎还必须遵守同一取消、轮次和事件语义，不能仅做到“能发起聊天请求”。

Java 分析器需要从单文件扩展到多模块依赖。分析进程能看到任务工作树，但它的输出仍是不可信输入：若直接把文件名、行号和摘要交给模型，一个错误或被替换的分析器可能泄露未授权路径，或者把旧文件内容描述为当前结果。无界目录遍历、绝对源码根和符号链接还可能越过任务工作树。

## 决策

### 安全动作只有一个实现

`createEngineAdapter(policy)` 返回带 `run(context)` 的适配器。`task.mjs` 先装配读、Java 查询和写工具，再把同一组工具对象交给适配器。写工具继续串行执行，在读取后核对 `expectedHash`，按模式发出精确内容审批，批准后再调 `authorize()`，最后由 `workspace.write` 再核对一次摘要。

`pi-adapter.mjs` 保持原 `ModelRuntime`、`SessionManager`、`createAgentSession`、事件订阅与释放逻辑。`opencode-adapter.mjs` 直接实现 OpenAI Chat Completions 兼容请求，支持服务器发送事件（SSE，即逐块文本响应）和普通 JSON、分段工具参数组装、每次请求读取当前令牌及 JSONL 历史。文本增量在到达时发出，事件数据、文本和工具参数累计字节即时受限；截断、异常结束及完成原因与工具调用不一致均报告失败。两种引擎都有 12 轮上限，第 12 轮仍要求工具时不再执行工具并报告失败。

正确做法：新引擎把模型消息转换成公共工具调用，工具错误安全返回模型或终止任务。错误做法：在 OpenCode 适配器里直接调用 `fs.writeFile` 修改 `ws.tree`，这会绕过审批、摘要与事件记录。

### 恢复范围包含引擎

`authority.json` 的 `scope` 计算加入 `policy.engine ?? "pi"` 与 `javaAnalysis`。缺省和显式 `pi` 得到同一范围，旧调用方不需要增加配置；改为 `opencode` 或未知值不能恢复原任务，也不得在恢复时新增或替换 Java 分析器。旧格式 scope 仅在当前仍为 Pi 且没有 Java 分析配置时接受，故兼容旧任务不能成为新增工具的后门。

OpenCode 历史固定为 `sessions/opencode-session.jsonl`，发现多个 JSONL 历史文件时拒绝猜测。沿用原 Pi 的初始化重试语义：如果进程在首次生成会话前退出，`resume` 可以建立历史；只有确实读到了历史消息时才宣称恢复了上下文。

### 分析器与交付边界分开

`Symbols` 的旧两种 CLI 模式继续输出原数组。只有 `--workspace` 输出结构化对象，自动发现深度和源码根数都有上限，常规文件大小、真实路径与根目录包含关系均校验。依赖先由 Java 程序结构接口（PSI，即源码语法与符号树）解析到 `PsiClass`，排除自身和基本类型后确定性排序；JDK 或工作区外类型没有伪造的文件位置。

`queryJavaWorkspace` 再执行独立安全检查：提交必须等于任务基准，符号文件必须在白名单内，白名单内符号与依赖的 SHA-256 必须等于返回前重新读取的文件摘要。白名单外内部依赖仅保留关系与类型名，路径、行号和摘要全部替换为 `null`，加上 `outsidePolicy: true`。

正确做法：新增依赖类别时让 Java 分析器输出候选，再由 Node 包装按相同白名单规则处理。错误做法：因为 `external: false` 就信任其 `file` 字段；该标记只是分析器声明，不是授权证明。

## 考虑过的备选方案

### 每个引擎各复制一份任务安全逻辑

这样初期抽取较少，但两个副本会在二次授权、串行写和恢复权限上漂移，因此不采用。公共任务层保留全部安全动作，适配器只处理模型协议。

### 引入 OpenCode 官方 SDK 或 CLI

官方实现可能带来更多功能，但本次约束是不新增 npm 或 Maven 依赖，而且外挂 CLI 的工具、进程与历史权限需要另行审计。本次只交付协议兼容适配器，不声称交付官方完整引擎或插件生态。未来改为官方制品时必须重新登记版本、许可和端到端验证。

### 让分析器直接决定可见路径

省去实时重读会更快，但无法证明结果仍对应当前文件，也无法以 `policy.files` 约束分析进程。保留二次检查；因此每批结果有额外文件读取，大型仓库与增量索引性能仍需实测。

## 后果

- 收益：默认 Pi 行为可继续由旧用例回归；第二引擎复用完全相同的工具安全边界；恢复不能切引擎；多模块依赖可以定位到工作区文件，同时未授权路径和摘要默认不泄露。
- 代价：OpenCode 适配器只实现当前 Chat Completions 子集，不含官方插件、完整能力协商或其二进制发行；每次分析启动 JVM，且二次摘要校验增加 I/O；PSI 能解析源码不等于项目可编译。
- 需要重新评估的触发条件：接入企业真实模型时验证不同供应商的 SSE 细节与错误格式；接入大型 Spring Boot 多模块仓库时测量冷启动、内存与外部类路径；需要增量索引时重新设计进程生命周期，不能取消任务工作树边界。

## 验证

```sh
cd worker && npm test
cd worker/java-analysis && mvn -B -ntp test-compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
# 用 target/test-classes、target/classes 与 target/classpath.txt 组成 classpath 后：
java org.cloide.analysis.SymbolsTest
```

`worker/test/engine-contract.test.mjs` 对两种引擎使用同一组断言，OpenCode 另有 JSON、动态令牌与预算用例；Java 工作区包装使用本地脚本替身，纯 Node CI 不依赖 Java。`SymbolsTest` 使用真实临时多模块源码与 Java PSI。上述本地测试都不能替代企业真实模型或真实 GitHub 仓库验收；实际运行记录见[开发日志](../../../../docs/logs/20261216-编码引擎适配与Java多模块符号分析.md)。

## 适用范围

- `worker/src/task.mjs`
- `worker/src/workspace.mjs`
- `worker/src/java-symbols.mjs`
- `worker/src/engines/`
- `worker/test/worker.test.mjs`
- `worker/test/engine-contract.test.mjs`
- `worker/java-analysis/src/main/java/org/cloide/analysis/Symbols.java`
- `worker/java-analysis/src/test/java/org/cloide/analysis/SymbolsTest.java`
- `docs/plans/20261216-编码引擎适配与Java多模块符号分析.md`
