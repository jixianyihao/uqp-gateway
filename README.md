# 统一多引擎查询平台（UQP / Unified Query Platform）

UQP 让个人、调度作业和智能体通过 `bd-cli`、JDBC 或其他 Trino 客户端，经统一查询网关（`uqp-gateway`）访问 Trino、Spark Connect、MySQL、ClickHouse 和 Doris，一站式完成身份认证、表级权限、租户与资源组治理、并发/用量限流和路由转发（独立在线只读入口作为可选高级扩展按需启用）。

## Kubernetes 生产部署

**[Helm 安装、升级与回滚](uqp-platform/deploy/k8s-production/README.md#helm-发布)** · [Helm Chart](uqp-platform/deploy/k8s-production/chart)

1. 向服务提供方取得 PostgreSQL、Kafka、企业身份接口和查询引擎的地址、账号及权限。启用历史归档时，另取得 Hive Metastore 和 S3 的连接信息。[外部资源交接](docs/production-deployment.md#1-申请资源与分工)
2. 在现有 Kubernetes 命名空间安装 Redis Sentinel 和 UQP 两个 Helm release。Redis 为 1 主 2 副本、3 个 Sentinel，同集群默认用 `redis://`，保留独立账号与副本确认。[Redis 生产手册](docs/redis-sentinel-production.md)
3. Console 就绪后登记已有引擎与 Proxy 组，用真实账号验证五种引擎，再逐步开放流量。[外部 Spark Connect 接入](docs/production-deployment.md#external-spark) · [上线验收清单](docs/production-deployment.md#8-密钥轮换扩缩容回滚与上线验收)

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
- 查阅[系统设计](docs/unified-query-gateway-design.md)，或从[文档总目录](docs/README.md)查找需求、运维和租户接入手册。

## 本机快速启动（Docker Desktop Kubernetes）

从[本机部署手册](uqp-platform/deploy/k8s-local/README.md)搭建环境、初始化演示租户并跑端到端测试。模块与单元测试见[开发指南](uqp-platform/README.md)。
