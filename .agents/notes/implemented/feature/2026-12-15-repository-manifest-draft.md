# Agent 笔记：仓库导入模块扫描

状态：已实现

## 先说结论

已绑定 GitHub 仓库可以通过 `POST /api/projects/{projectId}/repositories/{repositoryId}/manifest-draft` 让中控扫描默认分支，识别 Spring Boot JAR 与 React 静态站点模块并返回可提交给项目部署清单确认接口的 `cloide.dev/v1alpha1` 草案。扫描不落库、不自动确认；无法可靠识别、名称冲突、描述文件异常或被跳过的依赖树路径在 `unresolved`/`truncated` 中说明，用户修正后再确认版本。

## 问题

M2 导入已有项目需要识别模块和构建入口，无法可靠识别的模块应由用户指定。此前只有本地 `scripts/project/project.py` 扫描器和部署清单版本化接口；中控没有从 GitHub App 绑定仓库生成清单草案的后端入口，管理员只能离线扫描后手工提交，导入界面也无法拿到结构化结果与未识别项。

## 决策

- 新增 `RepositoryManifestDraftService` 与接口，权限要求项目开发者及以上；只扫描本项目活动绑定的仓库，仓库安装 ID 与当前 GitHub App 不一致拒绝，不会探测其他项目仓库或任意 URL。
- 复用 GitHub App installation token（contents read）：`resolveRef` 解析默认分支精确提交，`treeOf` 取树 SHA，再读取递归树与 blob；不持久化 token 或描述文件内容到数据库。
- 扫描规则与本地脚本保持一致：深度最多四层，跳过隐藏目录及常见构建/产物目录；识别 `pom.xml` 中 Spring Boot 打包（空或 jar）及 `package.json` 中 React + build 脚本；pnpm lock 决定 pnpm/npm。XML 解析禁用 DTD 与外部实体。
- 描述文件读取上限 64 KiB，blob 路径 SHA 校验 40 位十六进制；解析失败、缺失、过大、不支持编码/类型、服务名冲突都在 `unresolved` 列出，树响应截断或达到候选上限设置 `truncated=true`，不生成猜测服务。草案仍返回（可能 `services` 为空），由用户补充后再走既有确认版本接口。
- 响应包含纯清单 `manifest`、`unresolved` 字符串列表与 `truncated`，清单不混入扩展字段，可直接提交 `PUT /api/projects/{projectId}/deployment-manifest`。扫描不分配版本，确认仍按请求号幂等、`expectedVersion` 乐观并发。

## 考虑过的备选方案

- 让中控执行本地 `project.py` 扫描：中控不持有节点检出目录，GitHub App 已有按安装权限读取仓库的能力且不依赖额外主机文件系统挂载。
- 自动把识别结果写入部署清单版本：会把可能错误或冲突的猜测固化为确认记录；保持独立草案接口，由用户修正后显式确认。
- 扫描返回 422 而不是带 `unresolved` 的结果：无服务或部分模块无法识别时前端拿不到扫描到的其他模块；返回结构化草案与原因更利于用户补充。
- 允许调用方传分支或任意仓库 URL：扩大 GitHub API 访问面且偏离默认导入；只读绑定记录的默认分支。
- 解析全部源码或构建配置：会引入大响应、依赖解析和执行风险；只读取小型模块描述文件，复杂情况列入 `unresolved`。

## 后果

- 识别范围限于 Spring Boot JAR、React 静态站点和约定目录；多模块命名依赖目录名，冲突时需用户在清单中手工命名。
- 扫描依赖 GitHub API 可用性；网络/限流错误按既有错误码返回，不保存半成品草案。
- 真实企业仓库的复杂模块（Gradle、Monorepo 自定义脚本等）仍可能在 `unresolved` 中，需要导入界面让用户指定并复验。
- 每次调用实时扫描，仓库分支更新后重复调用会得到新草案；未接入前端界面，暂无持久化扫描历史。

## 验证

H2 `RepositoryManifestDraftTests` 覆盖识别/跳过路径、截断与异常描述文件、安装不匹配、未绑定仓库、名称冲突与草案确认；`GitHubIntegrationTests` 用真实回环 HTTP 与临时 RSA 密钥覆盖安装令牌、仓库树和 blob 读取。完整结果见[开发日志](../../../../docs/logs/20261215-仓库导入模块扫描.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/RepositoryManifestDraftService.java`
- `server/src/main/java/cloide/server/module/repository/RepositoryController.java`
- `docs/openapi/openapi-repository.json`
- `docs/ops/github-app-repositories.md`
