# UQP 企业级湖仓数据平台

UQP 面向企业内部团队，提供**自助分析、数据开发和统一治理**。业务人员和分析师可以通过智能体问数，在 Workspace 中复用查询、制作图表。数据工程师可以沿用同一份查询开发 ETL 作业。平台团队通过 Console 管理租户、数据源和计算配额。

[开始自助分析](docs/workspace-cli.md) · [开发与管理作业](docs/workspace-job-access.md) · [理解租户与权限](docs/concepts.md#product-scope) · [查看平台架构图](docs/unified-query-gateway-design.md#architecture-overview)

## 从一次问数到团队复用

> 最近 7 天，各渠道的客单价是多少？把这条查询保存到我的工作台。

1. **问数并保存。** 接入 `bd-cli` 的智能体用提问者的账号执行只读查询。启用工作台保存功能后，智能体可以返回结果和查询链接。
2. **查看与分享。** 在 Workspace 打开链接，点击 **只读运行** 即可查看表格或图表。同事获得查询的查看权限后，可以用自己的账号重新运行。每个人能读取哪些表取决于各自的数据权限。
3. **开发作业。** 如果团队每天都要用这项指标，工程师可以在 ETL 作业中引用已获授权的查询。提交时，Workspace 逐个节点检查源表读权限和目标表写权限。能查看运行记录的成员还需单独获得日志权限，才能查看脱敏日志。

## 共享计算资源，按租户和项目协作

多个部门可以共用 Trino 集群和企业 Airflow。管理员在 Console 分配租户配额、配置资源组和数据源。项目成员资格和作业授权决定谁能查看、修改或运行作业，企业权限中心的[数据角色](docs/table-authorization.md)决定账号能读写哪些表。

| 场景 | 执行方式 |
| --- | --- |
| 交互式 SQL 分析 | 分析网关把 Trino SQL 路由到 Trino 集群，按租户和资源组控制并发与用量。MySQL 等外部数据源通过 Trino Catalog 接入。 |
| 交互式数据开发 | Workspace 直连 Spark Connect，与 Trino 分析网关共用表级读写授权规则。 |
| 批量数据加工 | Workspace 将通过检查的作业交给企业 Airflow。企业已有的 Spark 批处理任务由 Airflow 调度，在 Kubernetes 上按需申请算力。 |

当前版本支持手动提交作业、跟踪运行和按授权查看日志。周期版本发布和补跑的设计与验收进度见 [Airflow 接入设计](docs/architecture/airflow-integration.md)和[实施计划](docs/superpowers/plans/2026-12-12-airflow-governance.md)。[租户角色与数据权限规格书](docs/architecture/workspace-permissions.md)列出了目标规则与当前实现的差异。

## Kubernetes 生产部署

分析核心与工作台通过两套 Helm Chart 独立发布。新增部门时，管理员可以在现有部署中配置成员、授权和配额。

1. **分析核心**包含 Trino 分析网关、Console 和用量计量服务。先接入企业身份与权限中心，确认所有网关都支持表授权接口。[部署手册](uqp-platform/deploy/k8s-production/README.md#helm-发布) · [核心 Chart](uqp-platform/deploy/k8s-production/chart)
2. **Workspace 工作台**使用独立数据库，按需接入 Spark Connect、JupyterLab 和已有 Airflow。[部署手册](uqp-platform/deploy/k8s-workspace-production/README.md) · [工作台 Chart](uqp-platform/deploy/k8s-workspace-production/chart)

<a id="微服务分层架构数据面与控制面分离"></a>
<a id="1-数据面在线查询分层架构"></a>
<a id="2-控制面与旁路支撑架构"></a>
<a id="微服务分层清单"></a>
<a id="一次查询的完整流程"></a>
<a id="分析查询链路uqp-gateway"></a>
<a id="网站查询链路uqp-gateway-serving"></a>
<a id="基础设施与企业集成契约"></a>
<a id="仓库结构"></a>

## 文档导航

| 要做的事 | 手册 |
| --- | --- |
| 了解租户、资源组、数据角色和审批的关系 | [平台治理概念](docs/concepts.md) |
| 了解分析查询、交互开发和批处理的执行路径 | [平台架构与源码索引](docs/unified-query-gateway-design.md#architecture-overview) |
| 开发 Workspace 与 Console 页面 | [统一前端手册](uqp-platform/uqp-sql-editor/README.md) |
| 管理租户、账号、数据源或处理提额审批 | [Console 操作手册](docs/console-user-manual.md) |
| 接入外部组件，安装、升级或验收生产环境 | [生产与 Helm 发布手册](uqp-platform/deploy/k8s-production/README.md) |
| 建立 Redis Sentinel、确认切主或恢复数据 | [Redis 运行手册](docs/redis-sentinel-production.md) |
| 归档查询用量、对账补录、接入收据或采集 Spark CPU | [用量归档手册](uqp-platform/deploy/usage-archive/README.md) |
| 开发、运行单测或搭建本机环境 | [本机开发与运行](uqp-platform/deploy/k8s-local/README.md) |
| 用 Agent 执行只读查询、处理结果与错误 | [Agent 查询指南](.agents/skills/uqp-query/SKILL.md) |
| 在智能体创建分析，回到 Workspace 查看、运行和编辑 | [跨端分析使用与部署手册](docs/workspace-cli.md) |
| 按一个修改点提交代码、说明方案变化和验证结果 | [贡献与提交规范](CONTRIBUTING.md) |

## 本机快速启动（Docker Desktop Kubernetes）

从[本机部署手册](uqp-platform/deploy/k8s-local/README.md)搭建环境、初始化演示租户并跑端到端测试。[模块目录](uqp-platform/deploy/k8s-local/README.md#modules) · [单元测试](uqp-platform/deploy/k8s-local/README.md#unit-tests)

独立运行上游 Trino Gateway 的用户可查阅[上游站点](uqp-platform/trino-gateway/docs/index.md)和 [Web UI 开发说明](uqp-platform/trino-gateway/docs/development.md#web-ui)。
