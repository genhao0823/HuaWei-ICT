# 独立 Java 符号查询

每次查询启动一个 JVM，用 IntelliJ Java 程序结构接口（PSI）得到类名、方法签名、文件、行号及源码 SHA-256。包名和方法重载由 PSI 解析。当前从 Maven Central 的 JetBrains `kotlin-compiler:2.0.21` 取得 `com.intellij` 实现；没有新增 Maven 依赖。该发布物的语法支持以实际固定版本为准，本分析不能替代项目编译和测试。

## 构建

在本目录运行：

```sh
mvn -B -ntp test-compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
```

用 Java 21 运行 `org.cloide.analysis.Symbols`，classpath 为 `target/classes` 加上 `target/classpath.txt` 中的条目；测试还需要在前面加入 `target/test-classes`。`target/` 是本地生成目录，不作为源码交付。

## 兼容的单文件与位置参数模式

原有两种调用方式及 JSON 数组输出保持不变：

```text
Symbols --file <Class[#method]> <fileName.java>     # 从 stdin 读取单个源码文件
Symbols <root> <Class[#method]> <relSourceRoot...>
```

例如位置参数可传仓库根、`org.cloide.orders.Orders#transition`、`examples/orders/api/src/main/java`、`server/src/main/java`。输出只含目标类/方法，不自动附带依赖对象。编码节点的 `query_java_symbols` 使用单文件模式，只把当前已授权文件的内容送入分析进程，不提供工作区路径。

## 多模块工作区模式

```text
Symbols --workspace <root> <Class[#method]> [--commit <40位小写SHA>] [--deps] [relativeSourceRoot...]
```

示例（classpath 以 `$CP` 表示）：

```sh
java -Xmx384m -Djava.awt.headless=true -cp "$CP" org.cloide.analysis.Symbols \
  --workspace /srv/task/worktree org.example.orders.Order#submit \
  --commit 0123456789abcdef0123456789abcdef01234567 --deps
```

未显式给源码根时，在工作区根下自动发现 `src/main/java` 与 `src/test/java`，根本身就是约定源码根时也支持（相对路径输出为空字符串）。发现深度上限为 5，最多返回 32 个根，跳过 `.git`、`node_modules`、`target`、`build` 等目录；遍历时拒绝符号链接。显式或发现的源码根都必须是工作区内真实目录，按工作区相对正斜杠路径字典序稳定排序。

`--workspace` 输出 JSON 对象：

```json
{
  "commitSha": "0123456789abcdef0123456789abcdef01234567",
  "sourceRoots": ["orders/src/main/java", "shared/src/main/java"],
  "symbols": [
    {"kind":"method","name":"submit(OrderRequest request)","file":"orders/src/main/java/org/example/orders/Order.java","line":12,"sourceSha256":"..."}
  ],
  "dependencies": [
    {"relation":"field","name":"org.example.shared.Money","file":"shared/src/main/java/org/example/shared/Money.java","line":3,"sourceSha256":"...","external":false},
    {"relation":"import","name":"java.util.UUID","file":null,"line":null,"sourceSha256":null,"external":true}
  ]
}
```

`--deps` 覆盖 `extends`、`implements`、`field`、`parameter`、`return` 和显式 `import`，支持数组及泛型中引用的类型。选择 `Class#method` 时，继承/实现、字段和 import 仍属于目标类，方法参数与返回类型只收集同名匹配的方法。结果排除目标自身和基本类型，去重并按 `relation/name/file` 排序；不传 `--deps` 时固定为 `[]`。

只有工作区内不超过 2 MiB 的常规文件会返回相对路径、真实类行号和 SHA-256。JDK、工作区外类型或没有物理文件的类型统一返回 `file: null`、`line: null`、`sourceSha256: null`、`external: true`。`--commit` 非法时抛出 `IllegalArgumentException`；未传时输出 `null`。该参数是当前工作树结果的提交标签，分析器不会自行执行 Git 命令证明提交存在；Worker 的可信基准来自已按任务 SHA 物化的隔离工作树，并在返回前再次核对提交和文件摘要。

## Worker 安全边界

为编码节点策略增加可选 `javaAnalysis` 对象：`java` 指向管理员安装的固定 JVM 绝对路径，`classpath` 是绝对路径数组。`query_java_workspace` 使用 `--workspace` 调用，默认附带 `--deps`，可选择干净的相对源码根。计划模式与构建模式都能使用这个只读工具。

Worker 不信任分析器的 JSON：每条符号必须在 `policy.files` 内，白名单内符号/依赖的摘要必须与返回前重新读取的当前文件一致。分析器对象中的额外字段不会透传。白名单外的内部依赖会降级成 `external: true`、`outsidePolicy: true`，路径、行号和摘要均为 `null`；绝不会向模型泄露未授权路径或哈希。未安装分析器时仍可使用普通源码读取工具。

## 纯 JDK 21 多模块测试

`SymbolsTest` 不用 JUnit 或其他测试 jar，直接调用真实 `Symbols.main`，创建并最终清理临时 `shared` / `orders` 多模块工程，覆盖旧模式、工作区自动发现、行号/摘要、六类依赖、JDK 外部类型及非法参数。

PowerShell 示例：

```powershell
mvn -B -ntp test-compile dependency:build-classpath "-Dmdep.outputFile=target/classpath.txt"
$analysisClasspath = 'target/test-classes;target/classes;' + (Get-Content -Raw target/classpath.txt).Trim()
java -Xmx384m "-Djava.awt.headless=true" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -cp $analysisClasspath org.cloide.analysis.SymbolsTest
```

POSIX Shell 可用 `CP="target/test-classes:target/classes:$(cat target/classpath.txt)"` 后运行 `java -cp "$CP" org.cloide.analysis.SymbolsTest`。真实临时 Java PSI 测试与 Worker 的纯 Node 脚本替身测试是两层验证；二者都不等同于目标企业仓库的编译、冷启动/内存测量或真机验收。
