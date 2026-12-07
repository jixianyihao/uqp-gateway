# 统一多引擎查询平台（UQP / Unified Query Platform）

UQP 让个人、调度作业和智能体通过 `bd-cli`、JDBC 或其他 Trino 客户端，经统一查询网关（`uqp-gateway`）访问 Trino、Spark Connect、MySQL、ClickHouse 和 Doris，一站式完成身份认证、表级权限、租户与资源组治理、并发/用量限流和路由转发（独立在线只读入口作为可选高级扩展按需启用）。

## Kubernetes 生产部署

**[Helm 安装、升级与回滚](uqp-platform/deploy/k8s-production/README.md#helm-发布)** · [Helm Chart](uqp-platform/deploy/k8s-production/chart)

1. 准备已有的 K8s 命名空间、公共 PostgreSQL、Kafka、Hive Metastore、S3 和企业权限接口，并在同命名空间部署自建零 PVC Redis Sentinel（1 主 2 从 + 3 Sentinel），为应用注入配置与凭据。[生产部署与企业接入手册](docs/production-deployment.md) · [自建 Redis Sentinel 手册](docs/redis-sentinel-production.md)
2. 填写五个运行镜像的 digest，通过 Helm 部署核心应用工作负载。Kafka → Iceberg 用量归档按需开启。租户 Spark Connect 4.3.0 池单独部署，可在 Driver 加载 stage listener 采集 executor CPU。[租户 Spark Connect 池](docs/production-deployment.md#6-租户专属-spark-enginespark-connect-430部署) · [CPU 采集与实测](uqp-platform/deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)
3. Console 就绪后初始化拓扑，用真实账号验证五种引擎，再逐步开放流量。[上线验收清单](docs/production-deployment.md#8-密钥轮换扩缩容回滚与上线验收)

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

- 概念、全链路治理流程与标准术语唯一出处，见[概念与流程框架（术语唯一出处）](docs/concepts.md)。
- 了解组件、身份传递、Proxy 分页和用量去向，见[架构与查询链路](docs/architecture/README.md)。
- 查找需求说明、概要设计、详细设计、公共服务与租户接入手册，见[文档总目录](docs/README.md)。

## 本机快速启动（Docker Desktop Kubernetes）

在已开启 Kubernetes 的 Docker Desktop 环境中，从仓库根目录进入 `uqp-platform/deploy/k8s-local/scripts`，先运行 `./build.sh` 和 `./deploy.sh`。部署就绪后可运行 `python3 verify-all-e2e.py --tenancy` 验证查询链路。[本机部署与演示租户](uqp-platform/deploy/k8s-local/README.md) · [开发、测试与排障](uqp-platform/README.md)
