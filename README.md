# UQP 企业级湖仓数据平台

UQP 面向企业内部团队提供**自助分析、数据开发与统一治理**：业务人员与分析师通过智能体（`bd-cli`）或 Workspace 复用查询与图表，数据工程师沿用同源权限开发 ETL 作业，平台与租户管理员通过 Console 管理租户、数据源与计算配额。

[平台设计](docs/design.md) · [生产交接手册](docs/production-handoff.md) · [企业接入契约](docs/contracts/README.md) · [使用指南](docs/user-guide.md) · [生产部署](docs/deploy.md) · [研发联调](docs/development.md)

## 从一次问数到团队复用

> 最近 7 天，各区域和渠道的订单量与客单价是多少？把这条查询保存到我的工作台。

1. **问数并保存**：接入 `bd-cli` 的智能体以提问者本人账号执行只读 Trino SQL，并将验证后的查询定义保存至本人工作台。
2. **查看与分享**：同事在 Workspace 打开分享链接仅共享定义，不共享结果；点击 **只读运行** 时始终按本人身份校验企业表权限与本人租户配额。
3. **开发批作业**：工程师在 ETL 作业中引用已获授权的查询；提交前 Workspace 逐节点检查源表 `READ` 与目标表 `WRITE`，运行记录与脱敏日志按各自作业 ACL 隔离。

## 场景解耦与双平面隔离

| 场景 | 执行方式 |
| --- | --- |
| **交互式 SQL 分析** | `uqp-gateway` 将 Trino SQL 路由至 Trino 集群，按租户与资源组控制并发和 1d/7d 用量（外部数据库统一挂载为 Trino Catalog）。 |
| **交互式数据开发** | Workspace 直连 Spark Connect 与 JupyterLab，与分析网关共用同一字节码 [TableAuthorizer](uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java) 校验表级读写权限。 |
| **批量作业调度** | [Airflow 3.4.1 托管与企业 Git 发布](uqp-platform/deploy/k8s-workspace-production/chart/README.md)。Workspace 提审、查看运行和受控日志。发布后由租户服务主体执行，企业可对接已有 Kubernetes 原生 Spark。 |

生产通过**分析核心**（[Chart #1](uqp-platform/deploy/k8s-production/chart)）与 **Workspace 工作台**（[Chart #2](uqp-platform/deploy/k8s-workspace-production/chart)）两套独立 Helm Chart 与独立数据库隔离发布；新增业务线在现有部署中配置租户、成员与配额即可。

[Workspace 工作台](uqp-platform/uqp-workspace/web) 和 [Console 管理控制台](uqp-platform/uqp-console/web) 是两个独立的前端应用，分别随各自的后端发布。配置 Console 公开地址后，管理员可从工作台的「管理控制台」链接在新标签页打开 Console。两端各自建立登录会话，不共用登录 Cookie。

## 文档导航

| 手册 | 内容范围 |
| --- | --- |
| [docs/design.md](docs/design.md) | 平台整体架构、核心术语表与租户/配额模型、三层权限与表授权（含 V4 作业 ACL 与 GA 边界）、网关扩展点、Airflow 路线与故障恢复 |
| [企业接入契约](docs/contracts/README.md) | 统一认证、组织路径、数据角色、表级读写的 OpenAPI 文件和各入口联调清单，含租户作业执行边界 |
| [docs/user-guide.md](docs/user-guide.md) | `bd-cli` / 智能体与 Workspace 跨端分析、Console 平台/租户管理员日常操作与典型运维 SOP |
| [docs/production-handoff.md](docs/production-handoff.md) | 面向企业内部 Agent / 运维交付团队的生产上线交接手册：架构红线、企业对接清单、分阶段发布 SOP 与 10 项上线验收闸门 |
| [docs/deploy.md](docs/deploy.md) | 双 Chart 隔离部署、ConfigMap/Secret/Kafka/企业集成契约、Redis Sentinel 建主与冷重建、可选 Iceberg 用量归档、密钥轮换与上线 10 项清单 |
| [docs/development.md](docs/development.md) | 代码目录、Workspace 与 Console 前端的独立开发和构建、Docker Desktop K8s 本机联调、全套单测与 E2E、分支与提交规范 |
| [.agents/skills/uqp-query/SKILL.md](.agents/skills/uqp-query/SKILL.md) | AI 智能体通过 `bd-cli --agent` 执行只读查数、Workspace 复用与错误恢复技能说明 |

独立运行上游 Trino Gateway 的用户可查阅[上游文档](uqp-platform/trino-gateway/docs/index.md)。
