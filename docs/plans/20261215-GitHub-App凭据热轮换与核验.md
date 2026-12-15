# 开发计划: GitHub App 凭据热轮换与核验

**日期**: 2026-12-15
**状态**: 已完成文件热读取、双 webhook 秘密宽限、核验接口与 H2/隔离 MySQL 回归；真实 GitHub 安装轮换演练待做

## 目标

GitHub App 私钥与 webhook 秘密可在企业部署侧热轮换，无需重启中控。平台管理员可以核验当前服务实际读到的凭据材料，并留下只含公钥指纹和来源标记的记录；接口不接收或返回秘密值。

## 任务清单

- [x] 私钥文件在每次签发短时 JWT 时重新读取；替换文件后下一次 GitHub 调用使用新私钥。测试验证旧公钥不能再验签新 JWT
- [x] 新增 `cloide.github.webhook-secret-file` 与 `cloide.github.previous-webhook-secret-file`，每次验签读取当前文件与旧文件，并兼容原 `cloide.github.webhook-secret`；新旧秘密都可验签，删除旧文件后旧签名被拒
- [x] 缺失或不可读的文件不参与验签；所有请求按原始字节做恒定时间 HMAC-SHA-256 比较
- [x] 新增只追加表 `github_app_credential_checks`（V98），记录核验人、幂等请求号、是否配置、私钥可读性、RSA 公钥 SPKI SHA-256、webhook 可用来源与时间；不保存私钥或秘密摘要
- [x] 仅平台管理员可调用 `POST /api/admin/github-app/credentials/check` 与 `GET /api/admin/github-app/credentials/checks`；POST 同一请求号重放返回原记录
- [x] 管理员核验返回 `appConfigured`、`privateKeyReadable`、`privateKeyFingerprint`、`webhookSecretReady`、`webhookSecretSources`，不含秘密；非管理员拒绝
- [x] 在隔离 MySQL 8.4 上验证 V1–V98 迁移、列类型与唯一请求约束
- [ ] 在企业真实 GitHub App 上用两把密钥与新旧 webhook 秘密演练切换

## 验证结果

2026-12-15 全量 H2 测试 1283 项通过；隔离 MySQL 8.4 上 V1–V98 共 98 条迁移与 GitHub 凭据用例 2 项通过。H2 单元测试覆盖私钥替换、webhook 文件切换/删除旧文件、缺失材料、幂等与权限、无秘密落库。具体时间与数量见[开发日志](../logs/20261215-GitHub-App凭据热轮换与核验.md)。

## 预期时间

按替换文件后下一次调用是否使用新材料、旧 webhook 秘密宽限是否按配置生效、核验记录是否不含秘密来验收，不按日历排期。

## 依赖关系

- 既有 GitHub App 配置与 webhook 接入
- 既有平台管理员鉴权 `/api/admin/**`

## 备注

数据库连接凭据仍由部署配置与文件管理，不在本计划内。GitHub 侧私钥撤销与 webhook secret 更新顺序由企业运维按手册操作；中控只提供本地热读取和核验记录。决策见[GitHub App 凭据热轮换与核验笔记](../../.agents/notes/implemented/feature/2026-12-15-github-app-credential-rotation.md)。
