# Agent 笔记：GitHub App 凭据热轮换与核验

状态：已实现

## 先说结论

GitHub App 私钥替换后，中控下一次签发短时 JWT 会自动读取新文件；webhook 秘密支持当前文件、轮换宽限旧文件与原有配置属性三种来源并存，删除旧文件后立即停止接受旧签名。平台管理员可以调用核验接口把当前材料状态写入只追加账本，记录只含私钥推导出的公钥 SPKI SHA-256 指纹和可用来源标记，不保存或返回私钥、秘密或其摘要。

## 问题

M4 要求增加 Git 凭据轮换。此前私钥文件虽然每次签发 JWT 时读取，但没有测试和说明保证替换语义；webhook 秘密只在启动时从属性读取，轮换必须重启中控，且没有管理审计能证明服务实际读到了哪把私钥、哪些秘密文件。企业轮换期间还需要短暂同时接受新旧 webhook 签名，避免 GitHub 设置切换与中控加载不同步导致投递失败。

## 决策

- 私钥解析抽成 `readPrivateKey`，每次 `jwt()` 重新读取 PKCS#8 PEM，并用 `RSAPrivateCrtKey` 推导公钥 SPKI SHA-256 指纹。指纹只能验证“当前读到的公钥是哪一把”，不暴露私有材料；不可读或格式不对时 `jwt()` 仍返回 `GITHUB_APP_NOT_CONFIGURED`。
- `GitHubApp` 增加 `webhook-secret-file` 与 `previous-webhook-secret-file` 属性；每次验签收集 `config`、`file`、`previous-file` 三类来源的非空秘密，逐一对原始字节做 HMAC-SHA-256 并恒定时间比较，任一匹配即通过。文件按请求读取，所以原子替换后立即热生效；缺失或不可读的文件跳过，全部为空时拒绝。
- 不把 webhook 秘密哈希写入数据库或返回给管理员：秘密可能是低熵口令，摘要会增加离线猜测面。只返回 `config/file/previous-file` 来源标签和是否就绪。
- 新增 `github_app_credential_checks`（V98）记录核验：`check_id`、`actor_id`、`request_id` 幂等唯一、配置/可读/就绪布尔、可空公钥指纹、来源列表与 UTC 时间；不存文件路径或秘密值。
- 接口放在 `/api/admin/github-app/credentials/check`（POST，请求体仅 `requestId`）与 `/checks`（GET，最近 50 条），由 Spring Security `/api/admin/**` 与服务内 `ProjectAccess.requireAdmin()` 双重限制；POST 同请求号重放返回原记录，不重复校验或写入。
- 兼容旧 9 参测试构造器和原 `webhook-secret` 属性；部署手册说明推荐文件方案与轮换顺序。

## 考虑过的备选方案

- 继续只用 `webhook-secret` 属性：需要重启中控，切换窗口会漏投递或拒绝合法旧签名。
- 只支持单一秘密文件：切换 GitHub 设置与中控文件更新之间没有宽限，并发投递会失败。
- 在核验记录保存秘密 SHA-256 作为状态指纹：秘密熵可能不足，公开摘要没有审计必要；公钥指纹已足够确认私钥。
- 提供在线提交新私钥/秘密的 API：会把长期密钥经管理台网络和请求日志传递，扩大泄露面；企业仍应使用密钥系统与文件权限投递。
- 核验接口直接调用 GitHub API：核验会依赖外网可用性和权限，且可能产生安装令牌；本地核验只确认材料可解析和来源就绪，真实调用验收仍由企业完成。

## 后果

- 运维替换文件后无需重启；下一次 GitHub API 调用或 webhook 验签使用新文件。私钥被替换后旧私钥不再被中控使用。
- 核验接口只证明本地材料；它不代表 GitHub 侧已接受新私钥或新 webhook secret，真实企业安装演练仍待做。
- 数据库凭据仍由部署配置与文件轮换，不在本能力内。
- 管理员每次核验写一行账本；同请求号幂等，列表只读最近 50 条，无自动清理策略。

## 验证

`GitHubCredentialTests` 覆盖：核验幂等与列表、公钥指纹与无秘密落库、缺失材料报告、非管理员拒绝、私钥文件替换后旧公钥无法验签、webhook 当前/旧文件双宽限及删除旧文件后拒绝旧签名。既有 GitHub 协议测试回归通过。隔离 MySQL 8.4 上执行 V1–V98 并验证 `github_app_credential_checks` 列类型、唯一约束与服务写入重放。详情见[开发日志](../../../../docs/logs/20261215-GitHub-App凭据热轮换与核验.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/GitHubApp.java`
- `server/src/main/java/cloide/server/module/repository/GitHubCredentialService.java`
- `server/src/main/java/cloide/server/module/repository/GitHubCredentialController.java`
- `server/src/main/resources/db/migration/V98__github_app_credential_checks.sql`
- `docs/ops/github-app-repositories.md`
- `docs/openapi/openapi-repository.json`
