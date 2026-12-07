# UQP 文档目录

生产侧安装 UQP 应用与 Redis Sentinel。其余公共服务和查询引擎由现场提供，应用团队配置连接与权限。[Helm 安装、升级与回滚](../uqp-platform/deploy/k8s-production/README.md#helm-发布)

## 入门

- 初次接手项目，先了解服务对象、查询入口与生产部署顺序。[项目首页](../README.md)
- 平台管理员与租户管理员的图文操作手册（含 26 张实机截图与 7 个高频场景 SOP）。[控制台操作手册](console-user-manual.md)
- 使用 `bd-cli` 的 Agent 可以按引擎查目录、执行只读 SQL、处理分页和本地结果文件。[Agent 查询指南](../.agents/skills/uqp-query/SKILL.md)

## 架构与设计

| 要了解什么 | 文档 |
| --- | --- |
| 概念、全链路查询与治理流程、分层限额、角色权限及已生效 vs 仅声明清单（术语唯一出处） | [概念与流程框架（术语唯一出处）](concepts.md) |
| 平台业务目标、角色边界、租户隔离与配额、Trino 原生路由复用、审批闭环与控制台信息架构 | [需求与控制台产品说明](requirements.md) |
| 组件分层、在线查询链路、Proxy 组粘滞寻址与异步计量流向 | [架构与查询链路](architecture/README.md) |
| 网关设计决策与实现，包括身份边界、请求与分页协议、路由、配额与计量、企业 SPI、数据模型和故障恢复 | [UQP 系统设计](unified-query-gateway-design.md) |

## 生产部署

| 工作 | 执行入口 |
| --- | --- |
| 现场依赖与凭据清单、企业工号对接、容量监控与上线验收 | [生产部署与企业接入手册](production-deployment.md) |
| 生产 Helm 安装、升级与回滚，离线制作和校验交付包，Adapter 迁移、Redis 切主与业务验收 | [Kubernetes 应用发布手册](../uqp-platform/deploy/k8s-production/README.md) |
| 无 PVC 1 主 2 从 Redis Sentinel 生产部署、切主与全量重建 | [Redis Sentinel 生产部署与恢复](redis-sentinel-production.md) |
| 对接企业内网 SSO / HR / 权限中心（统一工号）、SPI 替换与租户接入 | [企业身份、权限中心与工号集成](production-deployment.md#4-企业身份权限中心与工号集成) |
| 登记已有 Spark Connect 池、核对连接凭据及按租户验证查询 | [接入外部 Spark Connect](production-deployment.md#external-spark) |
| 按租户部署独占网关与双向门禁验收 | [按租户部署独占网关](production-deployment.md#按租户部署独占网关分析入口--在线入口) |

## 运维与开发

| 工作 | 执行入口 |
| --- | --- |
| 本机搭建 Docker Desktop Kubernetes、端到端测试、演示租户、登录、凭据轮换与排障 | [本机运行手册](../uqp-platform/deploy/k8s-local/README.md) |
| 查找 UQP 模块源码并运行单元测试 | [开发指南](../uqp-platform/README.md) |
| 获取各引擎输入、输出与 CPU 的字段口径，部署 Kafka → Iceberg 归档，恢复 checkpoint 或补录原生指标 | [历史用量与恢复手册](../uqp-platform/deploy/usage-archive/README.md) |
| 为目标 Spark 版本构建并加载 Driver listener，检查对应 Kafka 客户端依赖 | [Spark stage CPU listener 构建说明](../uqp-platform/uqp-spark-stage-listener/README.md) |
| 维护启用了独立收据的环境，检查 HTTPS 接收器权限、S3 保留与容量 | [独立收据接收器](../uqp-platform/deploy/usage-archive/receipts/README.md) |

## 上游 Trino Gateway

英文站点面向独立运行的 Trino Gateway，包含上游网关 Chart、Web UI 和历史会议材料。UQP 的企业 Console、整套平台安装和升级使用本页的产品手册。[上游文档入口](../trino-gateway/docs/index.md) · [上游 Web UI 开发](../trino-gateway/docs/development.md#web-ui) · [会议资料](../trino-gateway/docs/resources.md)
