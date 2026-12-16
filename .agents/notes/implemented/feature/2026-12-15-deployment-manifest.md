# Agent 笔记：项目部署清单确认版本

状态：已实现

## 先说结论

项目开发者或以上角色可以把已确认的 `cloide.dev/v1alpha1` 部署清单按项目保存为递增版本。后端按 schema 与路径/依赖安全规则校验清单；同一请求号重放返回原版本，`expectedVersion` 乐观锁阻止覆盖别人刚保存的新版本。GET 返回最近一次确认版本；没有确认过返回 404。

## 问题

导入已有工程时，模块识别可能不完整，需要用户在导入界面指定源码目录和构建入口；保存后要能重复读取和执行。仓库里的 `cloide.yaml` 在 Git 中，但平台侧也需要一份已确认的基线来回答“导入时确认了什么版本”。没有校验和版本边界时，恶意或错误清单会把绝对路径、`..`、未知字段或乱序依赖带入后续流程。

## 决策

- 表 `project_deployment_manifests` 按 `(project_id, version)` 唯一保存规范化 JSON；版本从 1 递增，记录请求号、确认人、清单 SHA-256 和 UTC 时间；`(project_id, confirmed_by, request_id)` 唯一支持幂等重放。
- `PUT /api/projects/{projectId}/deployment-manifest` 调用 `ProjectAccess.requireDeveloper`，GET 调用 `requireRead`。`expectedVersion` 首次必须为空或 0，已有版本必须等于最新版本。确认前锁 `projects` 行，串行分配版本号；重放查询先于版本检查，所以旧请求号重放不受最新版本变化影响，但同一请求号换清单返回 409。
- 校验与 `schemas/cloide-v1alpha1.json` 对齐但在 Java 内实现：顶层只允许 apiVersion/project/services/release 且必填；服务只允许 schema 定义的字段；应用类必填 source/build/artifact/health，中间件类必填 storage/recoveryCheck；路径拒绝绝对路径、反斜杠、冒号、空段、`.`（根目录单独允许）和 `..`；依赖必须是已定义服务且在 `release.order` 中先出现；`release.order` 必须恰好包含每个服务一次且无重复；secretRefs 必须大写引用名；清单 JSON 上限 256 KiB。
- 规范化 JSON 由 Jackson 序列化请求对象得到，SHA-256 据此计算；返回给调用方的是解析后的 JSON 节点。请求号重放比较 JsonNode 语义相等，不比较原始空白或键顺序。
- 清单保存为 JSON 而不是 YAML：Java 端不引入第二套 YAML 解析/校验路径，客户端提交前按已有本地工具或前端转换；仓库内 `cloide.yaml` 仍由 Git 管理和校验。

## 考虑过的备选方案

- 只依赖本地 `scripts/project/project.py` 校验：服务端无法阻止绕过工具的客户端提交越界路径或坏依赖，也无法提供版本与权限审计。
- 直接存原始字符串：重复确认只是字符串比较，空白或键顺序不同会被当成新版本且 SHA 不稳定；规范化 JSON 更可控。
- 自动写入 Git 仓库：平台当前没有安全的仓库写权限链路，清单纳入 Git 由开发者经正常 PR 完成；后端只保存确认版本。
- 允许 `expectedVersion` 省略覆盖最新版本：并发导入界面会悄悄盖掉别人的确认；要求显式版本号能返回 409 让调用方重读。

## 后果

- 项目和导入流程有可重复读取的已确认清单版本；未确认前 GET 返回 404。
- 清单字段比 schema 更严格的地方（如路径安全、secretRefs 大小写）可能拒绝部分手工草稿；按 `cloide-v1alpha1` schema 和本地工具生成的清单可通过。
- 保存版本不驱动发布或环境配置；后续需要显式读取该版本并生成变更。
- 原有最新版 GET 语义保持不变；最近历史摘要、指定历史版本和只读变更影响报告的边界见[部署清单版本历史与确定性变更影响分析](../architecture/2026-12-16-deployment-manifest-change-impact.md)。这些新增查询不会确认候选版本或触发发布。

## 验证

在 `server/` 用 JDK 21 运行：

```sh
sh ./mvnw -B -ntp test -Dtest=DeploymentManifestTests,ProjectPermissionMatrixTests
```

覆盖合法清单版本化、重放、请求号换清单冲突、expectedVersion 冲突、多种非法清单拒绝，以及角色/跨项目权限矩阵。隔离 MySQL 8.4 上已通过 V1–V93 迁移与版本用例（2026-12-15）。

## 适用范围

- `server/src/main/java/cloide/server/module/project/service/DeploymentManifestValidator.java`
- `server/src/main/java/cloide/server/module/project/service/DeploymentManifestService.java`
- `server/src/main/java/cloide/server/module/project/controller/DeploymentManifestController.java`
- `server/src/main/resources/db/migration/V93__project_deployment_manifests.sql`
- `docs/openapi/openapi-project.json`
