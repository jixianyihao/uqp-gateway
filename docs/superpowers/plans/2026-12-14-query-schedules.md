# 查询与作业定时计划实施计划

**目标**　查询作者能为已保存查询管理多个独立计划，并在作业页核对同一个作业的时间、时区与停用状态。

**架构**　复用 Workspace 的作业存储、授权和提交链。编辑器与作业页共用时间控件，Airflow 3 按已发布版本执行。生产发布仍由现有审核流程负责。

**技术栈**　React、TypeScript、Vitest、Java 25、Javalin、Jdbi、PostgreSQL 15。

## 全局约束

- 业务功能参照 [查询计划](https://docs.databricks.com/aws/en/sql/user/queries/schedule-query) 和 [作业触发](https://docs.databricks.com/aws/en/jobs/scheduled)。表达式使用现有 Airflow 五段 Cron 及其预设，禁止隐式套用 Quartz 六段表达式。
- 本次只改计划管理。文件和表事件、补数、任务依赖、按节点修复、Agent 操作授权各自单独验收。企业 Git 适配保持预留。
- 开发时仍按本人授权。已发布快照沿用租户服务主体，禁止通过编辑器停掉生产 DAG 或直接改写审核版本。

## 数据库审阅

| 对象 | 操作 | 恢复方式 |
|---|---|---|
| `ws_job` | 新增时使用原作业表。每个计划一条作业，按租户、可见范围、单任务查询编号及调度标签识别。 | 移除计划只清空周期并停用，保留作业、任务和运行历史。 |
| `ws_job.schedule_cron`、`timezone`、`enabled` | 修改计划先核对作业身份、权限与版本。时区与时间分列。 | 需要恢复时在作业编辑器重新填回原计划，生产版仍需履行审核。 |
| 已保存查询、审批记录及授权 | 仅读取可见的查询和状态。禁止按重名猜测作业。 | 无需迁移。发布、撤稿与运行记录仍由原流程管理。 |

本项没有新增表、列、索引或迁移脚本。回退应用前核查已创建的作业，避免重建重复计划。禁止清空运行历史作为回退手段。

## 实施和验收

相对路径从 `uqp-platform/uqp-workspace` 起算。

- [x] 在 `src/test/java/io/uqp/workspace` 覆盖多计划、失效查询、越权、并发更新和受保护版本。原版只有通用作业入口。
- [x] 在 `src/main/java/io/uqp/workspace/domain/engineering` 实现按查询列出、创建和按作业 ID 修改计划，沿用已有版本和发布校验。GET 只读，POST 带查询版本，PUT 带作业版本。
- [x] 在 `web/src/features/scheduling` 测试零点、周日、月底、时区和高级表达式，查询计划不允许空周期，手动作业允许。测试命令为 `pnpm --dir web test src/features/scheduling`。
- [x] 接入 `web/src/features/jobs/JobEditorModal.tsx` 与 `web/src/overlays/Modals.tsx`。列表读取失败不创建，同名作业不覆盖，拒绝保存时保留输入并提示重载。
- [x] 在 `web/src/pages/QueriesPage.tsx` 和查询详情按本人真实授权结果显示。检查退出和切租户，不沿用旧结果。
- [x] 使用独立 PostgreSQL 执行 Workspace 测试。运行前端边界检查、类型、静态检查、Vitest 和生产构建，核对提交只含本项源文件、测试、说明和配套静态资源。

## 接口与生效边界

相对地址均从 `/ws/api/v1` 起算。

| 接口 | 语义 |
|---|---|
| GET /query-schedules | 当前身份可管理的查询计划索引。 |
| GET /queries/{queryId}/schedules | 按保存查询 ID 读取可管理计划。 |
| POST /queries/{queryId}/schedules | 使用 `expectedQueryUpdatedAt` 核对查询版本，创建绑定该查询的单任务作业。 |
| PUT /queries/{queryId}/schedules/{jobId} | 核对查询绑定及作业版本 `expectedUpdatedAt`，按指定作业变更计划。已送审或发布的版本禁止从这里修改。 |

保留服务端返回的完整时间戳，包括微秒。编辑器更换连接、库、引擎或 SQL 后要先保存查询。作业编辑器更新携带 `expectedUpdatedAt`，老版通用作业客户端仍兼容。冲突时保留用户输入并提示重新加载。已保存的查询引用在提交前解析，审核通过后按发布快照执行。

隔离库测试覆盖预检期间另一位编辑者停用计划的情形，审批和 Git 提交均不得继续。真实企业 Git 的合并请求通知、Airflow 加载及线上触发需要在企业环境联调。
