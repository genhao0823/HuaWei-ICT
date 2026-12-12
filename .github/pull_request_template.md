## 改动点

<!-- 逐条列出改了什么、为什么改；小改动也要写，让 reviewer 一眼看懂。 -->

## 目标分支

> 发布 PR（`preview → main`）跳过本节，由队长按发布流程处理。

- [ ] 目标分支是 `preview`（不是 `main`）
- [ ] 分支已与最新 `preview` 同步（rebase/merge），`verify-docs.yml` 在分支中
- [ ] 一个 PR 只做一件事

## 验证

| 检查 | 命令 | 结果 |
|---|---|---|
| <!-- 例：后端测试 --> | <!-- `./mvnw test` --> | <!-- 通过 / 未运行（原因） --> |
| <!-- 改了迁移脚本或 MySQL 方言的 SQL：MySQL 集成测试 --> | <!-- `./mvnw -Pmysql-validation verify`，CI 的 Verify Server (MySQL validation) --> | <!-- 通过 / 未运行（原因） --> |

<!-- 未运行的检查必须写原因，不得留空后声称通过。 -->

## 关联材料

- 开发计划：`docs/plans/…`（如涉及）
- 决策笔记：`.agents/notes/…`（如涉及架构/契约/安全取舍）
- 接口契约：`docs/openapi/…`（如涉及接口变更）
- 比赛素材：`docs/competition/…`（如涉及五要素素材）

## 安全与仓库自查

- [ ] 不含凭据、AK/SK、MaaS Key、密码、Token、内网 IP
- [ ] 不含构建产物或本地工具目录（如 `.zcode/`）
- [ ] 已执行的 Flyway 脚本未被修改（如涉及数据库）
- [ ] 新增/修改的文档路径存在，`Verify Docs Links` 可通过
