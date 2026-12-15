# Agent 笔记：模型网关 API Key 轮换

状态：已实现

## 先说结论

项目负责人或平台管理员可以显式轮换项目模型网关的上游 API Key。轮换不修改其他策略字段，只把新密钥加密写回、版本号加一，并记一条只含掩码与摘要的审计记录。同一请求号重放返回原记录，同请求号换密钥或 `expectedVersion` 过期返回 409。项目成员可以看最近 50 条轮换记录，但看不到密钥明文。

## 问题

此前更换模型凭据只能调用整份策略 `PUT`，管理员需要重新回想并提交全部模型、基址、白名单、预算和单价字段；而且没有单独的轮换历史，无法回答什么时候由谁换了上游密钥。生产环境密钥轮换需要明确的版本冲突保护和幂等重试语义。

## 决策

- 新表 `project_model_gateway_key_rotations` 按 `(project_id, rotated_by, request_id)` 唯一，记录 `previous_version`、`version`、`api_key_sha256`、`api_key_masked`、`rotated_at`。只存摘要和末四位掩码，不存明文或密文。
- `POST /api/projects/{projectId}/model-gateway/rotate-key` 要求 `ProjectAccess.requireOwner`，要求非空 `apiKey` 最长 512、`requestId` 和 `expectedVersion` 为正整数。先锁 `project_model_gateways` 行，再按请求号查重放；重放同密钥返回原记录，同请求号不同摘要返回 `MODEL_GATEWAY_CONFLICT`。随后 `expectedVersion` 必须等于当前版本，否则 409。
- 新密钥使用既有 `CredentialCipher.encryptForProject(projectId, key)`（AAD 绑定项目）写入 `api_key_ciphertext`；策略 `version` 加一并更新 `request_id` 为本轮换请求号、`updated_by`、`updated_at`。旧策略 `PUT` 的 `requestId` 不再匹配且版本变化，重放不会覆盖新密钥。
- 不修改 `model/base_url/allow_insecure_http/source_files/预算/单价/租期`；已有编码任务租约保持有效，后续 `openSession` 读取最新策略密文，已在途单次 HTTP 请求不强行中断。
- `GET /api/projects/{projectId}/model-gateway/rotations` 遵循项目读权限，按 id 倒序最多 50 条，返回项目、前后版本、掩码、轮换人和时间。

## 考虑过的备选方案

- 继续只靠策略 `PUT` 换密钥：要重提所有策略字段，且没有轮换审计和“换密钥不影响其他设置”的语义。
- 在网关表直接加 `previous_key` 保留旧密钥宽限：上游密钥通常先启用新钥再撤销旧钥，代理每次重新读取当前策略即可；为单次请求宽限保存旧明文会增加泄露面。旧租约令牌仍可按既有租约轮换/宽限逻辑存在。
- 轮换记录保存密钥哈希用于校验就够但不能提供掩码，且摘要已足够检测同请求号换参数；因此额外保存末四位掩码只用于界面辨别。
- 让普通开发者轮换：模型凭据属于项目级策略，沿用维护/负责人权限边界。
- 轮换在未配置网关时自动创建策略：缺少模型和基址，无法推断，返回 404 让调用方先配置。

## 后果

- 凭据轮换有可审计历史，但只记录掩码，无法从历史恢复旧密钥；需要保留旧钥时应在上游侧控制撤销时间。
- 轮换后策略版本增加；并发 `PUT` 或旧版本重放会得到 409，客户端应重新读取策略。
- Git App 私钥与数据库凭据仍由部署文件/环境轮换，不在本接口范围；节点 Agent Token 已有独立轮换接口。
- 模型代理无需重启；已在途单次上游连接不会因轮换中断。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=ModelGatewayTests
```

覆盖轮换版本/审计/掩码、请求号重放与换密钥冲突、旧版本冲突、空密钥/非法版本、未配置项目 404、旧策略 PUT 重放冲突、成员读取轮换列表与开发者越权拒绝。隔离 MySQL 8.4 上已通过 V1–V96 迁移与模型网关用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/gateway/ModelGatewayService.java`
- `server/src/main/java/cloide/server/module/gateway/ModelGatewayController.java`
- `server/src/main/resources/db/migration/V96__model_gateway_key_rotations.sql`
- `docs/openapi/openapi-gateway.json`
