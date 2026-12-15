# E01 作业多上游依赖实施计划

**目标**　从顺序任务平滑升级到可核对的多上游作业，确保草稿、试跑与审核快照中的任务关系一致。

**架构**　继续使用现有 Workspace、企业 Git、Airflow 3 和租户服务主体。显式编排的任务采用稳定键和上游键列表。个人本地执行按拓扑顺序处理，生产由 Airflow 安排节点。旧作业始终保留原语义。

**技术栈**　Java 25、React、TypeScript、Vitest、PostgreSQL 15。相对路径从 `uqp-platform/uqp-workspace` 起算，Java 主目录为 `src/main/java/io/uqp/workspace`。

## 数据库存储审阅

只对新选择的编排写入既有 JSON。无 DDL、迁移或批量写入。

- `ws_job.tasks_json` 及批准快照内新增可选 `taskKey`、`dependsOn`。同一作业不能混用显式和隐式依赖。旧客户端不应编辑已采用新格式的作业。
- `ws_job_run.task_results_json` 保存稳定键与实际状态。用户仍按原作业运行查看权限读取。
- 示例为两个源节点 `clean` 与 `check`，下游 `{"taskKey":"daily","dependsOn":["clean","check"]}` 仅在两个上游都成功后执行。

## 验收任务

- [x] 先覆盖环、缺失引用、重复键、跨序依赖、上游失败和独立分支。后端在 `domain/engineering` 的作业保存、`JobTaskPreflight.java` 的解析、`EngineeringService.java` 的执行路径统一校验。旧作业保持原有行为。
- [x] 在 `web/src/features/jobs/JobEditorModal.tsx` 编辑上游、检查依赖并预览，`jobDraft.ts` 按旧格式或完整图保存。测试编辑、跨序依赖和改名，不把引用查询变成内联 SQL。
- [x] 在 `domain/governance/GitDagFile.java` 输出原生节点与依赖，旧 DAG 字节不变。审核清单显示依赖，后台不增加运行时个人表权限检查。
- [x] 在隔离 PostgreSQL 和 Redis 验证 `mvn -pl uqp-workspace -am test`。检查前端类型、边界、单测及构建。仅提交本特性和配套测试、文档、构建资源。

生产验证需要企业 runner 支持按节点接收已核准任务并验证所属版本。没有验证之前不启用到生产。已部署版本的撤回继续使用现有审核流程。

## 验证记录

隔离 PostgreSQL 与 Redis 环境完成 64 项后端测试，含七节点失败隔离、历史 DAG 摘要、权限变更和跨租户访问。Workspace 333 项测试、类型检查、ESLint、模块边界和生产构建通过。独立浏览器用合成的折叠屏指纹任务编辑汇合节点，确认保存请求保留两个上游。

旧版共享 Airflow runner 仅接收拓扑排序后的串行任务，失败即停，显式图只展示整单状态。Git 发布使用每节点唯一子运行 ID，重试保持同一标识。远端连接丢失时须在 Airflow 核实子运行，不能假定可自动重挂。生产仓库、企业 runner 和真实的合并通知尚未联调。
