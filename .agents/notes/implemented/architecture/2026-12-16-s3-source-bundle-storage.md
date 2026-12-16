# Agent 笔记：源码 bundle 的 S3 兼容对象存储与事务外回源

状态：已实现

## 先说结论

源码同步原来要求生成 bundle 的中控实例与处理下载的实例共享本地目录，路由到另一实例时会 404。现在 `SourceBundleStore` 默认仍用本地目录，也可通过 `cloide.source-sync.storage=s3` 复用已有 JDK 21 S3/OBS 客户端共享对象；每个实例只保留自己的已核验缓存，不新增 Maven 依赖，也不向 Agent 暴露对象存储地址或凭据。

开发者必须保持两条边界：`SourceSyncService.content(...)` 先在数据库事务内完成撤权与授权核验，提交后才打开本地文件或回源；远端字节必须完整通过体积与 SHA-256 校验并原子落入本地缓存，才能交给下载接口。真实多实例 OBS/MinIO 现场联调仍待具备凭据和云环境后验收，回环测试不能替代。

## 问题

`ArtifactFiles` 已能通过 S3 兼容对象存储共享制品，但 A2 的 `SourceBundleStore` 只把 bundle 原子移动到本机 `<root>/<sha2>/<sha>`。无共享 NFS 时，实例 A 出包后，实例 B 接收 `GET /api/source-agent/syncs/{syncId}/content` 会找不到文件。

直接把 `getObject` 加进原有 `open` 又会引入两个安全问题。内容寻址（用内容 SHA-256 作为对象地址）只有在实际字节确实匹配摘要时才成立，不能信任对象键或 `HEAD 200`；同时，S3 回源与重试可能很慢，不能把 MySQL 行锁一直持有到网络读完成。

## 决策

### 1. 复用一个无云厂商 SDK 的客户端，保留独立对象命名空间

`S3ObjectStorageConfig` 保留制品原有 10 参构造器及默认 HTTPS、仅字面回环可显式使用 HTTP、禁用重定向和 `toString()` 不输出 AK/SK 的规则。新增 `forPrefix` 只改变启动校验使用的配置键上下文，源码配置错误指向 `cloide.source-sync.s3.*`，不改制品既有错误语义。

源码存储有独立 `source-sync.s3.*`，prefix 默认 `source-bundles`。endpoint 留空时整套继承制品的 endpoint、region、bucket、AK/SK、path-style、HTTP 开关与超时，但不继承 `artifacts` 前缀；一旦显式设置源码 endpoint，就只读取源码侧连接参数，缺桶或凭据会启动失败，不混拼一半制品凭据。正确做法是共用连接时只配置制品参数和 `CLOIDE_SOURCE_SYNC_STORAGE=s3`；错误做法是指定源码 endpoint 后把源码 AK/SK 留空，期待自动借用制品凭据。

对象键固定为 `source-bundles/<sha2>/<sha>/bundle.git`（prefix 可配置），仍复用 `HEAD`、`PUT`、`GET`、`DELETE` 和既有 SigV4 重试行为。协议扩展只放 `cloide.server.client.storage`，不得在 repository 业务代码中自行签名 HTTP 请求。

### 2. 上传和重复生成都先证明字节完整

本地构造器 `(String directory, long maxBytes)` 和原子移动保留；传入文件必须是常规、非符号链接文件，实际大小满足 `0 < size <= maxBytes`，实际内容 SHA-256 必须等于传入摘要。伪造摘要的空文件、超限文件和目录不得触发远端请求。

S3 模式先把来源复制到受保护 `.staging` 并同步校验摘要与上限。远端不存在时上传这份已核验暂存文件；同摘要对象已存在时，`HEAD` 只用于决定是否需要 PUT，随后仍完整 GET 回读并核对字节数与 SHA-256，远端被同长度篡改也必须返回 `RESOURCE_CONFLICT`。两种路径都只在成功后原子安装本地缓存，暂存清理由资源 guard 完成，清理异常作为 suppressed 而不是覆盖主异常。

### 3. 回源是“下载、验证、原子缓存”，不是远端流量直接透传

回源指本地缓存未命中时从对象存储读取权威对象。`open(sha, expectedBytes)` 先检查 `<root>/<sha2>/<sha>` 的安全常规文件；有缓存时校验必要体积后复用，无缓存且为 S3 模式才 GET。

GET 响应体流式写入 `.staging`：不超过 `maxBytes`，给出数据库 `byte_count` 时还要严格相等；输出 `force(true)` 后完整核对 SHA-256。只有核验通过才用同文件系统 `ATOMIC_MOVE` 移到内容地址，并发落位时完整复核赢家并清理自己的暂存。对象不存在返回 `RESOURCE_NOT_FOUND`；体积或摘要不符删除暂存并返回 `RESOURCE_CONFLICT`；其他传输错误显式上抛，且不得留下可被 Controller 打开的未核验路径。

正确做法是全量与 `Range: bytes=<offset>-` 都从返回的已核验缓存路径读取，因此一次回源后的 Range 不再次 GET。错误做法是把远端 `InputStream` 直接返给 Controller：这样会在响应中途才发现篡改，也无法安全复用续传缓存。

### 4. 数据库事务只授权，存储 I/O 在提交之后

`SourceSyncService.content(...)` 在事务内继续按绑定行 → 同步行 → 授权行加锁，核验节点、代次、发起人权限、grant 密钥与期限、同步状态，并只记录 `bundleSha256` 和 `byteCount`。`tx.executeWithoutResult` 返回、取消写入已提交且行锁释放后，才调用 `bundleStore.open(sha, byteCount)`。

撤权分支仍先提交 `cancelled` 和授权删除，再在事务外抛错，失败分支不会调用存储。这个保证适用于撤权完成后的新请求；已经通过授权并正在响应中的下载不会被强杀，已经安装到节点的快照也不会被中控远程删除。

Recovery 账本继续只描述数据库事实，不增加对象存储健康检查或 S3 URL，也不修改 Agent 的 `bundleSha256`、`byteCount`、下载与 Range REST 契约。两侧的 `storageBackend()` 只返回安全的 `local` / `s3` 分类。

## 考虑过的备选方案

- **继续要求共享 NFS**：未采用为唯一方案。它能保留简单本地路径，但增加多实例基础设施耦合，与企业已有 OBS/S3 能力和云环境不匹配。
- **Agent 使用预签名 URL 直连对象存储**：未采用。它会绕开现有每次下载都重查撤权、grant 期限和节点归属的入口，并把对象存储拓扑暴露给下游。
- **远端流未经完整核验直接透传或用 Range 分段凑摘要**：未采用。无法在发送首字节前证明全对象完整，错误清理与 Agent 已写半包的判断也更复杂。当前选择最坏一次回源需下载全对象的确定性成本。
- **新增 AWS/OBS SDK**：未采用。当前只需受控体积的四种对象操作，已有 JDK SigV4 客户端及独立签名参考测试足够；零新增依赖也保持发行许可清单稳定。选型背景见[制品对象存储笔记](2026-12-02-s3-compatible-artifact-storage.md)。

## 后果

- 收益：制品与源码 bundle 两条大文件链路都不再强制共享磁盘；本地默认部署不变，源码与制品可独立切换或共享一套 S3 连接；远端篡改、半截对象和超限对象不会暴露给节点。
- 代价：每个实例仍需可写的本地目录，回源要有最多一个 bundle 的完整暂存空间，重复 store 同时可能有上传与远端复核两份暂存；本地命中只检查必要体积，不重算每次读取的 SHA，因此目录必须是受保护的进程私有缓存。单次 PUT 不含 Multipart，GET 响应体读取不自动重试，沿用既有客户端取舍。
- local 与 S3 切换只改变后端，不迁移历史对象。已有在途同步时应先排干，或把旧 bundle 按相同摘要补传；否则切换后的实例可能 404。撤权不直接删除同摘要远端对象，因为其他同步或其他实例仍可能引用；无引用对象成本控制仍需独立保留策略，不能用共享摘要计数以外的单实例删除替代。

## 验证

- `cd server && ./mvnw -B -ntp -Dtest=SourceBundleStoreS3Tests,SourceSyncTests,ArtifactFilesS3Tests,S3CompatibleObjectClientTests test`
- `SourceBundleStoreS3Tests` 使用回环 `HttpServer`，核对 SigV4 请求头、`x-amz-content-sha256` 与完整对象键；覆盖独立空缓存实例回源、Range、同摘要远端复核、同长度篡改、404、尺寸错误、暂存清理、幂等 DELETE、配置继承与显式配置防混拼。
- Controller/Service 集成用例让实例 A 上传、实例 B 全量与 206 下载，并在事务边界探针中确认 `open` 发生在提交之后；撤权后的全量与 Range 均断言对象存储请求计数不再增长。另有可控原子移动竞争用例钉住损坏赢家返回 `RESOURCE_CONFLICT`，不得退化为普通 I/O 重试。
- `node scripts/check-openapi.mjs`：本专题不改变 REST/OpenAPI 契约。
- 仍待现场：真实华为云 OBS 或 MinIO 桶、HTTPS、至少两个独立中控进程的共享下载/续传与撤权联调。不得把上述离线结果写成已完成云上验收。

## 适用范围

- `server/src/main/java/cloide/server/client/storage/`
- `server/src/main/java/cloide/server/module/repository/SourceBundleStore.java`
- `server/src/main/java/cloide/server/module/repository/SourceSyncService.java`
- `server/src/main/java/cloide/server/module/repository/SourceAgentController.java`
- `server/src/test/java/cloide/server/module/repository/SourceBundleStoreS3Tests.java`
- `server/src/main/resources/application.yml`
- `docs/tech-summary/deployment-options.md`
- [节点源码同步的受管 bundle 路线](2026-11-18-node-source-sync.md)
