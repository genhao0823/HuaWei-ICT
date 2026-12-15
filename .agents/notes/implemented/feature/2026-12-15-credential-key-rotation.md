# Agent 笔记：凭据主密钥多版本轮换与重加密

状态：已实现

## 先说结论

企业凭据 AES-256-GCM 主密钥现在按 `keyId` 分版本：`cloide.security.aes-gcm-key-id` 指向用于加密新密文的活动密钥，`cloide.security.aes-gcm-previous-keys` 保留只用于解密存量密文的旧密钥，密文信封固定为 `<keyId>:<base64>`。管理员可以通过 `/api/admin/credential-keys/status` 看待重加密行数，再用 `/reencrypt` 在单事务里把服务器、用户 AI 配置、项目模型网关和首管理员初始化令牌四张表迁移到活动密钥；任何存量密文无法解密都会返回 409 并整笔回滚。

开发者新增解密入口时必须复用 `CredentialCipher` 的信封解析，不得只检查硬编码 `v1:` 或跳过前缀；新增存放密文的表必须纳入重加密统计与四表事务，否则移除旧密钥后那类密文会永久无法解密（第一轮审计 U29 正是用户和引导路径漏了前缀校验）。

## 问题

此前 `CredentialCipher` 只接受单个 `AES_GCM_KEY`，密文写死 `v1:` 前缀，没有主密钥多版本能力。轮换主密钥时一旦把 `AES_GCM_KEY` 换成新值，已有 `servers`、`ai_user_provider_configs`、`project_model_gateways` 和 `auth_bootstrap_state` 里的存量密文全部无法解密，又不存在批量重加密入口和审计记录。另一方面，`decryptForUser` 与 `decryptForBootstrap` 没有校验信封版本前缀，`decryptForProject` 只硬编码检查 `v1:`，攻击面或配置错配时可能绕过版本校验。

## 决策

- `CredentialKeyRing` 是密钥材料的唯一持有者。它在启动阶段校验活动 keyId 与所有历史 keyId 匹配 `^[a-z][a-z0-9_-]{0,15}$`，活动密钥和每个旧密钥必须是合法 Base64 且解码严格为 32 字节，历史映射不得与活动 keyId 冲突；任一不满足抛 `IllegalStateException` 拒绝启动。对外只提供 `activeKeyId()`、`activeKey()`、`findKey(keyId)` 和按字母排序的不可变 `previousKeyIds()`，日志和响应不得打印密钥材料。
- `CredentialCipher` 保留单密钥构造器以兼容既有单测，内部包装为 `CredentialKeyRing.single("v1", key)`；Spring 注入使用 `CredentialKeyRing` 构造器。信封为 `<keyId>:<base64(iv || ciphertext || tag)>`；活动 keyId 为 `v1` 时与旧 `v1:` 格式完全一致。全部 `encrypt*` 一律使用活动密钥，全部 5 条解密路径（服务器字符串、服务器 char[]、用户、项目、引导令牌）共用严格信封解析：必须带冒号且前缀存在于密钥环，否则统一抛 `IllegalArgumentException("Credential envelope version is invalid")`。
- V110 表 `credential_key_reencryptions` 只记录 `reencryption_id`、`actor_id`、`request_id`、`target_key_id`、四张表的实际改写行数 `servers_reencrypted`/`ai_configs_reencrypted`/`model_gateways_reencrypted`/`bootstrap_reencrypted`、`already_current` 与 UTC `executed_at`；不保存密钥、明文、密文或摘要。`(reencryption_id)` 与 `(actor_id, request_id)` 唯一，另有 `executed_at` 索引。
- `CredentialKeyRotationService` 所有入口先 `ProjectAccess.requireAdmin()`。`status()` 只读扫描四张表：`servers` 三列中任意非空密文不以活动 keyId 开头计 1 台，其余三表每行密文按要求判断，空值不计。`reencrypt(UUID)` 先按 `(actor_id, request_id)` 查重；写操作放在 `TransactionTemplate` 单事务中，按 `servers` → `ai_user_provider_configs` → `project_model_gateways` → `auth_bootstrap_state` 固定顺序 `ORDER BY ... FOR UPDATE` 锁行，逐列用原 AAD 解密后立即用活动密钥重加密并只更新变更行，同事务插入审计。并发重放撞唯一键时整笔回滚，再在事务内用 `FOR UPDATE` 当前读原审计记录返回。缺旧密钥、前缀未知或 GCM 校验失败统一转成 `BusinessException(ErrorCode.RESOURCE_CONFLICT)`，data 仅含 `reason=credential_decrypt_failed`，不携带底层异常或密文/明文。
- `already_current` 表示本次检查中无需改写的非空密文字段/行数：`servers` 按列计数，其余三表按行计数；第二轮重加密所有改写计数为 0，`already_current` 汇总剩余已为活动密钥的密文数量。时间写入与返回都截断到微秒，与 MySQL `DATETIME(6)` 对齐，保证幂等重放记录相等。
- 控制器暴露 `GET /api/admin/credential-keys/status`、`POST /api/admin/credential-keys/reencrypt`（要求非空 `requestId`）与 `GET /api/admin/credential-keys/reencryptions`（最近 50 条，`id DESC`），沿用 `/api/admin/**` 管理员边界并在服务层再次校验。

### 正确做法

- 轮换顺序：先配置新活动密钥，同时把仍在使用的旧密钥放进 `cloide.security.aes-gcm-previous-keys`，再查 `/status` 并调用 `/reencrypt`，确认 `totalPending=0` 且业务读写正常后才移除旧密钥。
- 新解密入口通过 `CredentialCipher` 现有方法解密，不自行截取 `substring(3)` 或假设前缀一定是 `v1:`。
- 任何新增凭据密文列都要加入 `status()`、`reencrypt(UUID)` 和审计计数；重加密事务内先解密再立即用活动密钥加密，不解密后长期持有明文。

### 不要这样做

- 不要把历史旧密钥写进数据库表或审计记录，也不要让 `previousKeyIds()` 返回 Map 或密钥字节：数据库备份或审计读取不应扩大密钥泄露面。
- 不要在缺少旧密钥时只重加密能解密的部分行提交事务；必须整笔回滚并保留原密文，避免半轮换状态。
- 不要在日志、异常消息或响应里拼入密文、明文或底层 JCE 异常细节；对外原因只使用 `credential_decrypt_failed` 这类固定标识。
- 不要修改 V1–V109 迁移脚本或把新表塞进旧迁移；本轮新增严格使用 V110。

## 考虑过的备选方案

### 轮换时直接覆盖唯一密钥并在下次启动前离线批量重加密

看起来不需要维护密钥环，但离线脚本必须拿到新旧两把密钥并改全部四张表，失败时无法用事务原子回滚，也没有管理员可见的幂等审计；放在应用内单事务中使用 `FOR UPDATE` 更可验证。

### 读取时按需惰性重加密（读到旧密文才改写）

可以把重加密成本摊薄，但只在某些行被读取时才迁移，`status()` 永远难以判断何时能安全移除旧密钥；长期未访问的凭据会阻止旧密钥退役，且同一行可能被并发读触发重复写。统一显式批处理更可审计。

### 新旧密钥都从单个 `AES_GCM_KEY` 轮换文件/派生链自动推导

派生链无法表达企业外部 KMS 或人工注入的多把密钥，也不便于明确列出仍在使用的旧 keyId；显式的 `aes-gcm-key-id` 与映射更直接，失败原因也不会泄露密钥材料。

### 继续使用硬编码 `v1:` 前缀并把新密钥也叫 v1

这样能省掉前缀解析，但旧密文无法与新密文区分，轮换后旧数据直接失效；只有显式版本前缀才能同时支持新旧密文并存和安全退役旧密钥。

## 后果

- 收益：主密钥可以在不中断服务的情况下按版本切换；四张表的存量密文有单事务、可回滚、可统计的迁移路径；U29 修复后所有解密路径统一拒绝异常前缀；审计和接口均不暴露任何密钥或凭据内容。
- 代价：轮换期间必须同时保留旧密钥直到 `status()` 归零，配置管理比单密钥复杂；重加密会在事务内锁定四张表的相关行，企业大表需要在维护窗口评估锁范围与耗时；当前只覆盖四张已知密文表，未来新增密文存储必须手动接入。
- 需要重新评估的触发条件：新增其他凭据密文表、引入外部 KMS/HSM、大数据量导致单事务锁表时间不可接受，或需要无人值守自动轮换。
- 企业真实存量库升级与多实例逐台切换顺序尚未演练；本轮验证覆盖 H2 与一次性隔离 MySQL 8.4 实例。

## 验证

在 `server/` 用 JDK 21 运行相关 10 个测试类：`CredentialCipherTests`、`AesGcmKeyConfigTests`、`CredentialKeyRotationTests`、`AiUserProviderConfigServiceTests`、`BootstrapTokenServiceImplTests`、`ModelGatewayTests`、`ServerServiceTests`、`ServerSshServiceTests`、`ServerControllerTests`、`AppPropertiesTests`，共 192 项通过；`test-compile` 通过。隔离 MySQL 8.4.9 上 `CredentialKeyRotationMySqlValidationIT` 3 项通过，Flyway V1–V110 共 110 条迁移成功；首次运行发现 `DATETIME(6)` 微秒截断使重放记录时间不等，修正后通过。契约与文档校验命令：

```sh
node scripts/check-openapi.mjs
node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs
node .agents/skills/hwict-docs/scripts/check-docs-links.mjs
```

详情见[开发日志](../../../../docs/logs/20261215-凭据主密钥多版本轮换与重加密.md)。

## 适用范围

- `server/src/main/java/cloide/server/security/CredentialCipher.java`
- `server/src/main/java/cloide/server/security/CredentialKeyRing.java`
- `server/src/main/java/cloide/server/config/AppProperties.java`
- `server/src/main/java/cloide/server/config/AesGcmKeyConfig.java`
- `server/src/main/java/cloide/server/module/system/CredentialKeyRotationService.java`
- `server/src/main/java/cloide/server/module/system/CredentialKeyRotationController.java`
- `server/src/main/resources/db/migration/V110__credential_key_reencryptions.sql`
- `server/src/main/resources/application.yml`
- `docs/openapi/openapi-system.json`
- `docs/tech-summary/database-design.md`
