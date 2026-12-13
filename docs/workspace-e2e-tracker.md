# UQP 湖仓数据平台本机联调记录

本文保存 2026-12-11 的本机验证记录。以下通过数与当时的镜像、样例数据和演示配置对应。新版本请按[当前架构](unified-query-gateway-design.md#architecture-overview)、[表授权手册](table-authorization.md)和[企业 Airflow 接入设计](architecture/airflow-integration.md)分别验收。

## 环境和验证边界

| 范围 | 当时验证的内容 | 在生产环境还要核实 |
| --- | --- | --- |
| [分析核心](../uqp-platform/deploy/k8s-production/chart) | 网关、Console、用量计量服务。通过 Trino Catalog 访问本地 MySQL 样例库。 | 本企业的 Catalog、账号、表权限标识、路由和计量事件。 |
| [Workspace](../uqp-platform/deploy/k8s-workspace-production/chart) | 工作台独立部署，接入本地 Airflow 2.10.5、JupyterLab 4 和 Spark Connect 4.0.5。 | 企业已有 DAG、调度执行身份、原生 Kubernetes Spark 的资源分配和运行关联。 |
| 数据库 | 分开使用 `uqp_gateway`、`uqp_workspace` 和 `uqp_airflow`，交叉连接测试均遭拒。 | 部署环境的数据库账号和访问范围。数据库隔离不能证明同一租户下的作业授权正确。 |
| 工作台多副本 | 验证部分跨副本操作、Redis 缓存、结果导出、取消和权限拒绝。 | 用真实负载测试容量和故障处理。注册用户数不能直接用作并发测试数。 |

本机演示 DAG 可以使用个人会话回调，生产按企业调度约定处理。页面可访问、界面有计划配置和单次触发成功，都不足以证明周期作业已在企业 Airflow 生效。

## 历史验证结果（2026-12-11）

| 验证维度 | 命令 / 入口 | 实测结果 |
| --- | --- | --- |
| **双生产 Helm Chart 测试** | `deploy/k8s-production`（`generate_core.py --check` + `unittest`）& `deploy/k8s-workspace-production` | Chart #1 **27/27 PASS**（仅 3 核心服务）；Chart #2 **4/4 PASS**（含硬拦截控制面密钥） |
| **Java 后端编译与单测** | `uqp-gateway-plugin` / `uqp-console`（含 `UiApiContractTest`）/ `uqp-workspace` / `uqp-redis-client` | **189/189 + 317/317 + 15/15 + 5/5 = 526/526 PASS（0 失败）** |
| **前端检查、单测与双面构建** | `pnpm typecheck` / `pnpm lint` / `pnpm test` / 品牌扫描 / 双面 `pnpm build` | 0 TS 错误 / 0 ESLint 错误 / **76/76 PASS** / 0 品牌词 / Workspace & Console 双包构建成功 |
| **3 库 PostgreSQL 双向隔离** | `uqp_gateway` / `uqp_workspace` / `uqp_airflow` 交叉直连测试 | **6/6 全部拒绝**（`FATAL: permission denied for database`） |
| **K8s 2 副本全链路实机 E2E** | 真实 K8s 集群（2 副本 `uqp-workspace` + `uqp-gateway` + `uqp-console` + `uqp-airflow` + `uqp-jupyter` + `uqp-spark-connect` + `uqp-trino`） | **26/26 PASS（0 失败）**：Trino `tpch × mysql` 跨库联邦 JOIN、直连 Spark Connect ETL + 同源 403 `TABLE_DENIED`、JupyterLab 4 真实 PySpark 内核执行、Airflow 2.10.5 双通道 DAG Run 与真实日志、Pod A→Pod B 跨副本轮询/导出/缓存命中/Pub/Sub 取消、CSRF 403、SSRF 400、OIDC PKCE S256、V2 RBAC、限流 429、Prometheus `/metrics` |
