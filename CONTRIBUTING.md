# UQP 贡献与提交规范

## 一次只解决一个问题

围绕一个用户可验收的行为组织改动。跨端功能可以同时包含 CLI、服务端、网页、测试和文档，保证单次变更可以独立验证和回退。其他重构、重排、格式化或升级另行提交。

开始前查看 `git status --short` 和相关差异，保留已有工作。改动完成后回看用户原意，说明解决了什么问题、实际验证了什么、仍有什么限制。若实施方案发生变化，先在原对话中说明原因、用户影响和回退办法，再继续受影响的工作。涉及权限、持久化、协议兼容、资源成本或部署范围时，在 PR 中同步记录。

## 分支与提交消息

新功能分支建议使用 `codex/<简短英文主题>`，例如 `codex/workspace-cli-queries`。已有协作分支沿用项目约定。提交标题使用 `类型(范围): 动作和结果`，用具体动词表达用户能验收的变化。

| 类型 | 用途 |
| --- | --- |
| `feat` | 新增行为或用户能力 |
| `fix` | 修复缺陷或错误结果 |
| `perf` | 改进性能，附相同口径的测量结果 |
| `refactor` | 保持外部行为的内部调整 |
| `test`、`docs`、`ci`、`build` | 独立的测试、文档、流水线或构建调整 |

范围选主要负责模块，如 `workspace`、`bd-cli`、`gateway`、`console`、`sql-editor` 或 `deploy`。跨端行为选一个主要范围，在正文列出关联模块。破坏兼容性时在范围后加 `!`，正文给出迁移和回退方式。

```text
feat(workspace): 让员工在网页打开智能体保存的查询

个人命令行书签原先只能在本机查看。工作台按本人身份保存查询，
重复请求返回原 ID，网页运行时重新检查权限。离线用户保留本地模式。

验证覆盖并发重试、跨租户拒绝和网页修改后 CLI 读取。
回退时先撤下客户端默认地址，再关闭服务端开关，保留已保存查询。
```

## 提交前检查

1. 只暂存本次修改。已跟踪文件可用 `git add -p -- <文件>` 逐段核对，新文件用 `git add -- <文件>` 明确指定。查看 `git diff --cached --stat`、`git diff --cached` 和 `git diff --cached --check`。同一文件中的其他人改动单独保留。
2. 禁止提交个人 Token、Cookie、私钥、真实数据样本、查询溢写和本机历史。构建目录和依赖缓存不纳入功能提交。仓库已跟踪的前端制品按发布流程生成和审阅。
3. 更新用户可见的选项、接口、环境变量、权限或错误处理时同步更新文档。变更执行路径或下线组件时，从根 README 的一个用户场景出发，核对架构图、页面帮助、CLI 与智能体示例、部署清单和验收步骤。以服务端实际接受的请求和部署产物为依据，分别说明当前可用、按需接入、计划中和历史兼容的能力。数据库沿用追加式 Flyway 迁移，记录对存量数据、索引、锁和回退的影响。
4. 跨端功能至少覆盖正常使用、未授权访问、重试或失败恢复。PR 区分实际执行、模拟依赖、跳过和未执行。性能结论注明账号数、并发、数据规模、测量范围及 P95。

## 选择相关验证

从仓库根目录按影响范围执行。Java 构建使用 JDK 25。依赖测试数据库、Redis 和容量验证的配置见[跨端分析手册](docs/workspace-cli.md)。

```powershell
mvn -f uqp-platform/pom.xml -B -ntp -pl uqp-workspace,bd-cli -am test
pnpm --dir uqp-platform/uqp-sql-editor typecheck
pnpm --dir uqp-platform/uqp-sql-editor lint
pnpm --dir uqp-platform/uqp-sql-editor test
pnpm --dir uqp-platform/uqp-sql-editor build
python -m unittest discover -s uqp-platform/deploy/k8s-workspace-production -p "test_*.py" -v
```

使用 [PR 模板](.github/pull_request_template.md) 记录验收和回退。涉及部署时，把制品生成、环境变更和上线验收分开记录。提交规范不自动执行提交、推送或发布。
