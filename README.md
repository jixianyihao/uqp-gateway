# 统一多引擎查询平台（UQP / Unified Query Platform）

UQP 通过 Workspace、bd-cli 和智能体提供数据分析。Trino SQL 经分析网关路由，Workspace 直连 Spark Connect，两条路径复用企业权限中心和公共表级授权模块。Console 管理租户和资源。批处理沿用共享 Airflow 和原生 Kubernetes Spark。

**[租户角色、数据权限与验收规格](docs/architecture/workspace-permissions.md)** · [表级读写权限与发布手册](docs/table-authorization.md) · [智能体与工作台共享分析](docs/workspace-cli.md)

## 企业调度

[作业授权、运行记录与日志手册](docs/workspace-job-access.md) · [Airflow 与原生 Kubernetes Spark 接入设计](docs/architecture/airflow-integration.md) · [实施顺序、验收与回退](docs/superpowers/plans/2026-12-12-airflow-governance.md)

## Kubernetes 生产部署

**[Helm 安装、升级与回滚](uqp-platform/deploy/k8s-production/README.md#helm-发布)** · [Helm Chart](uqp-platform/deploy/k8s-production/chart)

1. 向服务提供方取得 PostgreSQL、Kafka、企业身份接口和查询引擎的地址、账号及权限。启用历史归档时，另取得 Hive Metastore 和 S3 的连接信息。[外部资源交接](uqp-platform/deploy/k8s-production/README.md#1-申请资源与分工)
2. 在现有 Kubernetes 命名空间安装 Redis Sentinel 和 UQP 两个 Helm release。Redis 为 1 主 2 副本、3 个 Sentinel，同集群默认用 `redis://`，保留独立账号与副本确认。[Redis 生产手册](docs/redis-sentinel-production.md)
3. Console 就绪后登记已有引擎与 Proxy 组，用真实账号验证五种引擎，再逐步开放流量。[外部 Spark Connect 接入](uqp-platform/deploy/k8s-production/README.md#external-spark) · [上线验收清单](uqp-platform/deploy/k8s-production/README.md#8-密钥轮换扩缩容回滚与上线验收)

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
| 了解产品边界、租户、资源组、限额和审批 | [产品与治理](docs/concepts.md) |
| 查架构图、请求与分页协议、数据模型和故障行为 | [系统设计](docs/unified-query-gateway-design.md#architecture-overview) |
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
