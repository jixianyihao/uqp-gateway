# UQP 湖仓工作台与治理控制面 — 端到端落地跟踪总表

> **定位**：基于 **All-in-Trino 3 服务极简分析核心**（`uqp-gateway` + `uqp-console` + `uqp-usage-meter`）与独立无状态多副本 **UQP 统一湖仓工作台**（`uqp-workspace`），外挂真实专业执行引擎（**Trino 联邦多集群 + 原生 MySQL Catalog**、**Apache Airflow 2.10.5 调度器**、**真实 JupyterLab 4 / PySpark 4.0.5 实例**、**直连 Spark Connect 4.0.5 ETL（三层零绕过鉴权）**），构建**纯中文、全链路多租户隔离、零裁剪 25 大模块、双 Helm Chart 独立部署、3 库双向硬隔离、生产级 HA 与安全加固**的企业级开源湖仓平台。

---

## 0. 已锁定架构与安全隔离基线（大道至简 + 生产级）

| 决策项 | 锁定结论 |
| --- | --- |
| **Chart #1 极简 3 服务分析核心** | [`deploy/k8s-production/chart`](uqp-platform/deploy/k8s-production/chart)（`name: uqp`）：仅部署 `uqp-gateway`（纯 Trino 联邦网关 + 原生 Java AST）、`uqp-console`（独立中文治理控制面）、`uqp-usage-meter`。彻底下线并删除 `uqp-gateway-serving`、`uqp-db-adapter-*`、`uqp-spark-adapter`、`uqp-sql-parser`；外部业务库 `uqp-biz-mysql` 作为原生 Trino Catalog（`mysql`）挂载。 |
| **Chart #2 独立工作台与专业执行引擎** | [`deploy/k8s-workspace-production/chart`](uqp-platform/deploy/k8s-workspace-production/chart)（`name: uqp-workspace`）：无状态 2 副本管理面（`replicas >= 2`），零裁剪保留全部 25 大湖仓模块，原生编排 **Apache Airflow 2.10.5**（调度与任务日志）、**JupyterLab 4 + PySpark 4.0.5**（交互式容器实例）与 **直连 Spark Connect 4.0.5**（ETL 通道，零绕过三层鉴权：SSO 会话 + Redis 租户并发槽位 + 同源企业表级 AuthZ）。 |
| **3 库严格双向库隔离** | `uqp_gateway`（`uqp_admin`）、`uqp_workspace`（`uqp_workspace_app`）、`uqp_airflow`（`uqp_airflow_app`）三库物理/逻辑隔离 + PostgreSQL 双向 `REVOKE ALL`（实测 6/6 跨库连接均 `FATAL: permission denied for database`）；Chart #2 硬拦截全部控制面 Secret。 |
| **Phase 2 生产级 HA 与安全加固** | Redis 跨副本执行态（`ws:exec:{id}`）+ Redis Pub/Sub 跨 Pod 取消（`ws:exec:cancel`）+ 可插拔 `SpillStorage`（本地+Redis 跨副本镜像 / S3 SigV4）；标准 OIDC Authorization Code + PKCE (`S256`)；显式 CSRF `Origin/Referer` 守卫（403）；Redis 登录滑窗限流（429）；DNS 解析型 RFC1918/元数据 SSRF 防护（400）；V2 统一资源级 RBAC（`ws_acl`）；权限感知 Redis 结果缓存；Prometheus `/metrics` 全量暴露；Advisory Lock 定时 TTL 表清理。 |

---

## 1. 端到端进度总览

| 阶段 | 目标 | 当前状态 | 实测出口结果 |
| --- | --- | --- | --- |
| **M0 – M2** | 前端去品牌纯中文化、双面独立构建、双 Helm Chart 解耦与 CI 闭环 | `已完成` | 外部品牌词 0 命中；76/76 前端单测全绿；独立控制台纯治理模式通过 |
| **V2 全功能湖仓** | 补齐 25 大湖仓模块 + 5 域垂直高内聚重构 | `已完成` | Flyway V1+V2 34 表迁移；全部模块实库持久化与真实执行 |
| **All-in-Trino 瘦身 + 专业引擎 + Phase 2 生产加固** | 物理删除 5 个冗余组件；原生 Trino `mysql` 联邦；接入真实 Apache Airflow 2.10.5 / JupyterLab 4 / Direct Spark Connect；2 副本 HA + OIDC PKCE + CSRF/SSRF/限流/RBAC/缓存/Prometheus | `已完成` | `uqp-gateway-plugin` **189/189**、`uqp-console` **317/317**、`uqp-workspace` **15/15**、`uqp-redis-client` **5/5**；双 Helm Chart **27/27 + 4/4**；K8s 实机 **26/26 E2E + 6/6 3库隔离全通过** |

---

## 2. 最新全链路实测快照（2026-12-11）

| 验证维度 | 命令 / 入口 | 实测结果 |
| --- | --- | --- |
| **双生产 Helm Chart 测试** | `deploy/k8s-production`（`generate_core.py --check` + `unittest`）& `deploy/k8s-workspace-production` | Chart #1 **27/27 PASS**（仅 3 核心服务）；Chart #2 **4/4 PASS**（含硬拦截控制面密钥） |
| **Java 后端编译与单测** | `uqp-gateway-plugin` / `uqp-console`（含 `UiApiContractTest`）/ `uqp-workspace` / `uqp-redis-client` | **189/189 + 317/317 + 15/15 + 5/5 = 526/526 PASS（0 失败）** |
| **前端检查、单测与双面构建** | `pnpm typecheck` / `pnpm lint` / `pnpm test` / 品牌扫描 / 双面 `pnpm build` | 0 TS 错误 / 0 ESLint 错误 / **76/76 PASS** / 0 品牌词 / Workspace & Console 双包构建成功 |
| **3 库 PostgreSQL 双向隔离** | `uqp_gateway` / `uqp_workspace` / `uqp_airflow` 交叉直连测试 | **6/6 全部拒绝**（`FATAL: permission denied for database`） |
| **K8s 2 副本全链路实机 E2E** | 真实 K8s 集群（2 副本 `uqp-workspace` + `uqp-gateway` + `uqp-console` + `uqp-airflow` + `uqp-jupyter` + `uqp-spark-connect` + `uqp-trino`） | **26/26 PASS（0 失败）**：Trino `tpch × mysql` 跨库联邦 JOIN、直连 Spark Connect ETL + 同源 403 `TABLE_DENIED`、JupyterLab 4 真实 PySpark 内核执行、Airflow 2.10.5 双通道 DAG Run 与真实日志、Pod A→Pod B 跨副本轮询/导出/缓存命中/Pub/Sub 取消、CSRF 403、SSRF 400、OIDC PKCE S256、V2 RBAC、限流 429、Prometheus `/metrics` |
