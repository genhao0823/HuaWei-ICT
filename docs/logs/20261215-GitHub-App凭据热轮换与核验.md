# 开发日志: GitHub App 凭据热轮换与核验

**日期**: 2026-12-15
**状态**: 已完成文件热读取、双 webhook 秘密宽限、核验接口与 H2/隔离 MySQL 回归；真实 GitHub 安装轮换演练待做

## 本次完成

- `GitHubApp` 每次签发 JWT 重新读取 PKCS#8 私钥并按 `RSAPrivateCrtKey` 推导公钥 SPKI SHA-256 指纹；新增 `webhook-secret-file`、`previous-webhook-secret-file` 属性，每次验签读取当前/旧秘密文件并兼容旧 `webhook-secret`，任一来源匹配即通过，缺失或不可读文件跳过。
- 新增 `GitHubCredentialService`、`GitHubCredentialController` 与 `V98__github_app_credential_checks.sql`：平台管理员可幂等核验并读取最近 50 条记录，只保存公钥指纹和可用来源标记，不保存或返回秘密值。
- 新增 `GitHubCredentialTests`、`GitHubCredentialMySqlValidationIT`；更新 OpenAPI、部署手册、数据库设计、M4 进度、开发计划与决策笔记。

## 验证

2026-12-15 15:52（Asia/Shanghai）在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest='GitHubCredentialTests,GitHubIntegrationTests,GitHubComparePathsTests'
sh ./mvnw -B -ntp test
```

定向 11 项通过（`GitHubCredentialTests` 4、`GitHubIntegrationTests` 5、`GitHubComparePathsTests` 2）；15:53 全量 1283 项通过，0 失败、0 错误、0 跳过。覆盖核验 idempotency/列表、公钥指纹与无秘密落库、缺失材料报告、非管理员拒绝、私钥文件替换后旧公钥无法验签、webhook 当前/旧文件双宽限与删除旧文件后拒绝旧签名，以及既有 GitHub 协议回归。

15:55–15:56 在隔离 MySQL 8.4 一次性容器（经 SSH 隧道连回环，库名 `cloide_validation_ghcred`）运行：

```sh
sh ./mvnw -B -ntp -Pmysql-validation -Dit.test=GitHubCredentialMySqlValidationIT test-compile failsafe:integration-test failsafe:verify
```

2 项通过；Flyway 成功执行 V1–V98 共 98 条迁移，V98 列类型、可空公钥指纹、唯一核验号与唯一请求约束，以及服务写入/重放通过。容器、镜像和 SSH 隧道已删除，本地和远端 13306 均无监听。

`node scripts/check-openapi.mjs`：20 份契约全部通过（仓库契约 21 个端点）；`node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`：42 篇 active 笔记通过；`node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`：328 篇文档链接通过。

## 下一步

在企业真实 GitHub App 上用两把私钥与新旧 webhook 秘密演练切换，确认 GitHub 侧撤销顺序；数据库凭据轮换仍待补。提交 PR 自审后合入 preview。
