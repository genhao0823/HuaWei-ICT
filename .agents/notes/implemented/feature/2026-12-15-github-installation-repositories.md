# Agent 笔记：GitHub 安装可访问仓库目录

状态：已实现

## 先说结论

新增 `GET /api/projects/{projectId}/repositories/available`（仅平台管理员），使用 `metadata:read` installation token 列出当前 GitHub App 安装可访问的仓库，只保留 owner 与 `cloide.github.owner` 一致者，返回 `remoteId/ownerName/repoName/defaultBranch/privateRepository/boundToProject`，按仓库名排序；`total_count` 大于单页返回数时 `truncated=true`。接口只读，不绑定或创建仓库。

## 问题

现有导入接口按仓库名直接连接，导入界面无法获取当前安装已授权的仓库列表；管理员只能从 GitHub 手工查找名称，出错只能在调用后得到 404/409。M2 要求以仓库安装权限完成导入，前置的可见仓库目录缺失。

## 决策

- 新增只读项目级列表接口，复用既有 GitHub App 配置；权限沿用 connect 的 `requireAdmin` + 项目 `requireRead`。
- 使用 `metadata:read` installation token 调用 `/installation/repositories?per_page=100`；只保留 owner 与配置组织一致、字段有效且通过 `GitHubApp.checkedName` 的仓库，避免把安装可访问的其他组织仓库暴露到本项目目录。
- 单页最多 100 个，按仓库名不区分大小写排序；`total_count` 大于本页返回数组大小时标记 `truncated`，提示客户端列表不完整；不自动分页扩大远端请求。
- `boundToProject` 只查当前项目的 `project_github_repositories` 绑定；不区分其他项目绑定（管理员管理范围），不触发任何写入或 GitHub 创建操作。
- GitHub 响应缺少仓库数组或不可读时返回 409；未配置/网络/5xx 沿用 `GitHubApp` 的 503 语义。

## 考虑过的备选方案

- 沿用 connect 按名称查找：导入界面无法发现可用仓库，也不展示哪些已绑定；目录接口便于选择与避免重复绑定。
- 调 GitHub App JWT 直接列安装仓库：需要额外端点且可能返回所有安装；使用当前配置 installation 的短时 installation token 更贴合现有边界。
- 返回全部安装可访问仓库：可能暴露其他组织仓库给项目 UI；按配置 owner 过滤与 connect 的创建/导入边界一致。
- 自动分页读取全部仓库：增加远端请求数和响应大小；当前单页 100 加 `truncated` 明确边界，后续可扩展游标。

## 后果

- 只增一个管理员只读端点；旧接口/绑定流程不变。
- 安装仓库超过 100 个时列表不完整但明确标记；前端需要提示或允许手工输入。
- 真实 GitHub 安装的仓库可见性、分页与组织权限仍需企业环境复验；前端导入界面尚未消费该接口。

## 验证

H2/真实回环 HTTP `GitHubIntegrationTests#listsAvailableInstallationRepositoriesAndMarksProjectBindings` 覆盖安装令牌、目录路由、组织过滤、绑定标记、排序与权限调用；既有 manifest draft/publish 用例回归通过。详情见[开发日志](../../../../docs/logs/20261215-GitHub安装可访问仓库目录.md)。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/RepositoryService.java`
- `server/src/main/java/cloide/server/module/repository/RepositoryController.java`
- `server/src/test/java/cloide/server/module/repository/GitHubIntegrationTests.java`
- `docs/openapi/openapi-repository.json`
- `docs/ops/github-app-repositories.md`
