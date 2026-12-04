# UQP 文档目录

生产安装从 Helm 手册开始。应用由 UQP 发布，公共服务由现场团队提供，租户 Spark Connect 池单独配置。[Helm 安装、升级与回滚](../uqp-platform/deploy/k8s-production/README.md#helm-发布)

## 入门

- 初次接手项目，先了解服务对象、查询入口与生产部署顺序。[项目首页](../README.md)
- 使用 `bd-cli` 的 Agent 可以按引擎查目录、执行只读 SQL、处理分页和本地结果文件。[Agent 查询指南](../.agents/skills/uqp-query/SKILL.md)

## 架构

| 要了解什么 | 文档 |
| --- | --- |
| 当前部署了哪些服务，一次查询如何认证、分配、取页和计量，哪些状态保存在 Adapter | [架构图、组件清单与查询流程](architecture/README.md) |
| 身份、治理、引擎路由、网站入口和企业集成的设计原则 | [概要设计（HLD）](unified-query-gateway-hld-v2.md) |
| 接口、配置、Redis 脚本、分页协议和各模块的设计规约 | [详细设计（LLD）](unified-query-gateway-lld-v2.md) |

## 生产部署

| 工作 | 执行入口 |
| --- | --- |
| 在已有 K8s 命名空间安装、升级、回滚 UQP，配置镜像 digest、发布前置 Secret、维护副本 | [Kubernetes 应用发布手册](../uqp-platform/deploy/k8s-production/README.md) |
| 分配团队责任，申请公共 Redis、PostgreSQL、Kafka、Hive Metastore、S3 与业务引擎 | [生产主手册 · 申请资源与分工](production-deployment.md#1-申请资源与分工) |
| 对接 SSO、HR、表级权限，映射租户成员、服务账号和第三方目录 | [企业登录、权限中心和租户集成](production-deployment.md#4-企业登录权限中心和租户集成) |
| 部署租户 Spark Connect 4.3.0，配置池 token、TLS、网络、Iceberg 与 S3 身份 | [租户 Spark Connect 池](production-deployment.md#5-租户-spark-connect-池) |
| 配置环境拓扑，使用真实账号完成五引擎探针，分批放量 | [首次上线与放量](production-deployment.md#6-首次上线与放量) |

## 运维与开发

| 工作 | 执行入口 |
| --- | --- |
| 本机搭建 Docker Desktop Kubernetes，构建、部署、运行端到端测试，初始化演示租户 | [本机部署与安全手册](../uqp-platform/deploy/k8s-local/README.md) |
| 查找模块源码、运行单测、登录 Console、轮换密钥和排查常见故障 | [开发与运维指南](../uqp-platform/README.md) |
| 获取各引擎输入、输出与 CPU 的字段口径，部署 Kafka → Iceberg 归档，恢复 checkpoint 或补录原生指标 | [历史用量与恢复手册](../uqp-platform/deploy/usage-archive/README.md) |
| 为目标 Spark 版本构建并加载 Driver listener，检查对应 Kafka 客户端依赖 | [Spark stage CPU listener 构建说明](../uqp-platform/uqp-spark-stage-listener/README.md) |
| 维护启用了独立收据的环境，检查 HTTPS 接收器权限、S3 保留与容量 | [独立收据接收器](../uqp-platform/deploy/usage-archive/receipts/README.md) |

## 历史验收与实施计划

| 日期 | 材料 |
| --- | --- |
| 2026-12-03 | [生产候选验收记录](production-readiness-2026-12-03.md)，含本机实测、覆盖范围和目标环境待签收项 |
| 2026-12-03 | [用量持久化实施计划](superpowers/plans/2026-12-03-usage-history.md) |
| 2026-12-03 | [查询资源指标实施计划](superpowers/plans/2026-12-03-query-resource-metrics.md) |
| 2026-12-04 | [Spark Connect 按 stage 采集 executor CPU 实施计划](superpowers/plans/2026-12-04-spark-stage-listener.md) |
