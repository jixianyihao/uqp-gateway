# 统一多引擎查询平台（UQP / Unified Query Platform）

UQP 让个人、调度和 AI Agent 通过 `bd-cli`、JDBC 或其他 Trino 客户端查询 Trino、Spark Connect、MySQL、ClickHouse 和 Doris。分析网关统一处理身份、表权限、租户配额和路由，网站应用使用独立的只读入口。

## Kubernetes 生产部署

**[Helm 安装、升级与回滚](uqp-platform/deploy/k8s-production/README.md#helm-发布)** · [Helm Chart](uqp-platform/deploy/k8s-production/chart)

1. 准备已有的 K8s 命名空间、公共 PostgreSQL、Redis、Kafka、Hive Metastore、S3 和企业权限接口，为应用注入配置与凭据。[生产部署与企业接入手册](docs/production-deployment.md)
2. 填写五个运行镜像的 digest，通过 Helm 部署八个应用工作负载。Kafka → Iceberg 用量归档按需开启。租户 Spark Connect 4.3.0 池单独部署，可在 Driver 加载 stage listener 采集 executor CPU。[租户 Spark Connect 池](docs/production-deployment.md#5-租户-spark-connect-池) · [CPU 采集与实测](uqp-platform/deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)
3. Console 就绪后初始化拓扑，用真实账号验证五种引擎，再逐步开放流量。[首次上线与放量](docs/production-deployment.md#6-首次上线与放量)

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

- 了解组件、身份传递、Adapter 分页和用量去向，见[架构与查询链路](docs/architecture/README.md)。
- 查找概要设计、详细设计、公共服务与租户接入手册、历史验收和实施计划，见[文档总目录](docs/README.md)。

## 本机快速启动（Docker Desktop Kubernetes）

在已开启 Kubernetes 的 Docker Desktop 环境中，从仓库根目录进入 `uqp-platform/deploy/k8s-local/scripts`，先运行 `.\build.ps1` 和 `.\deploy.ps1`。部署就绪后可运行 `python verify-all-e2e.py --tenancy` 验证查询链路。[本机部署与演示租户](uqp-platform/deploy/k8s-local/README.md) · [开发、测试与排障](uqp-platform/README.md)
