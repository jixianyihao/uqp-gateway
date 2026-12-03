# 统一多引擎查询平台（UQP / Unified Query Platform）

基于开源 `trino-gateway` 构建的企业级统一多引擎查询网关与治理平台：人工、调度作业、AI Agent 与网站应用通过标准 Trino 协议（及自研 `bd-cli`）统一查询 **Trino**、**Spark（Spark Connect）** 及扩展库（**MySQL / ClickHouse / Doris**）。认证、表级权限、租户配额、资源组限流、路由选路与审计全部收口在网关与控制台，底层引擎只信任网关签名并专注执行。

---

## 微服务分层架构

```mermaid
flowchart TB
  subgraph L1["L1 · 客户端与接入层"]
    U["分析与智能体客户端\n(bd-cli / JDBC / Python / BI / 调度 / AI Agent)"]
    W["网站与数据产品\n(标准 Trino 协议)"]
  end

  subgraph L2["L2 · 统一网关层（同镜像双态物理隔离）"]
    GW["uqp-gateway（分析网关 · 8443）\n认证 · 表权限 · 租户/资源组 · 占位 · 零拷贝翻页"]
    GWS["uqp-gateway-serving（网站网关 · 8443）\n零配置库 · 零 Redis · 数据源白名单 · 只读透传"]
  end

  subgraph L3["L3 · 控制面、SQL 解析与异步计量层"]
    CON["uqp-console（管理控制台 · 8443）\n数据源与加密凭据 · 租户/资源组/规则 · Token · 快照下发"]
    SP["uqp-sql-parser（SQL 解析 · 8090）\n非 Trino 抽表与只读检查"]
    UM["uqp-usage-meter（异步计量 · 8081）\n兜底释放占位 · 原子累加 1d/7d 用量"]
  end

  subgraph L4["L4 · 引擎执行代理层（Headless StatefulSet）"]
    SPA["uqp-spark-adapter（8080）\nTrino 协议 → Spark Connect"]
    DBA["uqp-db-adapter 分析池（8080）\nJDBC 执行与护库"]
    DBAS["uqp-db-adapter 网站池（8080）\n固定副本控连接"]
  end

  subgraph L5["L5 · 计算引擎、基础设施与企业外部系统"]
    TR["Trino 集群\n(原生执行 + trino_rg 兜底)"]
    SCS["Spark Connect (SCS)"]
    DB[("MySQL / ClickHouse / Doris")]
    PG[("PostgreSQL 15\nuqp_gateway / trino_rg")]
    RD[("Redis 主备\n并发占位 + 1d/7d 用量")]
    KF[["Kafka\n审计与完成事件"]]
    ENT["企业外部系统（SPI）\nSSO · HR · 表级权限中心"]
  end

  U --> GW
  W --> GWS
  GW --> TR & SPA & DBA
  GWS --> DBAS
  GWS -.->|湖查询按需| TR
  SPA --> SCS
  DBA & DBAS --> DB

  GW --- SP & PG & RD
  GW -.-> ENT
  CON --- PG
  CON -.->|30s 只读快照| GWS
  CON -.->|凭据拉取| DBA & DBAS
  GW & GWS & TR & SPA & DBA & DBAS -.->|审计/完成记录| KF
  KF -.-> UM -.-> RD
```

> 实线：在线查询执行链路；虚线：配置同步、外部鉴权、审计投递与异步计量。

---

## 微服务分层清单

| 层级 | 服务 / 组件 | 部署形态 | 端口 / 协议 | 核心职责 | 关键依赖 |
| --- | --- | --- | --- | --- | --- |
| **L1 客户端接入** | `bd-cli` | 客户端二进制 | HTTPS（Trino 协议） | 内置平台 CA，`--cid` 切换数据源，支持人工 REPL、本地 SQLite 历史/书签与 `--agent` 只读截断溢写 | `uqp-gateway` |
| **L2 统一网关** | `uqp-gateway` | 无状态 Deployment | `8443` HTTPS / `9404` Metrics | 分析/调度/Agent 唯一入口：认证、表级权限、租户与资源组限流、Redis 占位、流式零拷贝翻页（4KB 窥探释放）、转发签名、审计投递 | PG 15、Redis、Kafka、`uqp-sql-parser`、企业 SPI |
| **L2 统一网关** | `uqp-gateway-serving` | 无状态 Deployment（同镜像 + 快照 PVC） | `8443` HTTPS / `9404` Metrics | 网站/看板独立入口：零配置库、零 Redis、不调解析服务；校验服务账号、数据源白名单与只读后直接透传 | `uqp-console`（30s 快照 + PVC 兜底）、Kafka |
| **L3 控制与解析计量** | `uqp-console` | 无状态 Deployment | `8443` HTTPS（Web UI + REST API） | 管理数据源目录与加密凭据、租户/资源组/分组规则/临时提额、服务账号与 Token、Trino 兜底树；向网站网关与 `db-adapter` 提供内部只读接口 | PG 15（`uqp_gateway`、`trino_rg`）、`uqp-gateway`、企业 SSO/HR/权限 |
| **L3 控制与解析计量** | `uqp-sql-parser` | 无状态 Deployment | `8090` HTTP（Python + sqlglot） | 仅服务分析网关的非 Trino SQL（Spark / MySQL / Doris / ClickHouse）：抽表、判读写、拒多语句与非法注释 | 无外部状态 |
| **L3 控制与解析计量** | `uqp-usage-meter` | 无状态 Deployment | `8081` HTTP（`/livez` `/metrics`） | 消费 Kafka 后端完成记录：兜底释放未释放占位，按 `queryId` 幂等累加 1d/7d 组级与账号级用量 | Kafka、Redis |
| **L4 执行代理** | `uqp-spark-adapter` | Headless StatefulSet | `8080` HTTP（Trino 协议外壳） | 验网关签名，将 Trino 协议转为 Spark Connect 调用在 SCS 执行，支持平滑排空与完成审计 | Spark Connect（SCS）、Kafka |
| **L4 执行代理** | `uqp-db-adapter`（分析池 / 网站池） | Headless StatefulSet（物理分池） | `8080` HTTP（Trino 协议外壳） | 验网关签名，执行 MySQL/ClickHouse/Doris 查询并护库（超时、行数、字节、单库并发），按池隔离连接数 | `uqp-console`（凭据拉取）、业务库、Kafka |

### 核心链路与隔离边界

- **分析链路（`uqp-gateway`）**：鉴权 → SQL 解析与表级权限校验 → 租户归属与资源组匹配 → Redis 并发占位与 1d/7d 用量检查 → 签名转发至 Trino 转发组或 Headless Adapter Pod → 翻页流式零拷贝透传并当场释放占位。
- **网站链路（`uqp-gateway-serving`）**：与分析网关同代码、物理彻底隔离，不连配置库、Redis、SQL 解析服务与企业目录；依赖 `uqp-console` 每 30 秒下发的只读快照与本地 PVC 兜底，分析侧故障零波及网站 SLA。
- **控制面与异步计量**：所有治理配置在 `uqp-console` 在线生效（分析网关 10s–30s、网站网关 30s、Trino 兜底树 1s 热生效，零重启）；后端查询完成后写入 Kafka，由 `uqp-usage-meter` 异步累加用量回 Redis。

---

## 基础设施与企业集成契约

| 外部依赖 | 架构约定 |
| --- | --- |
| **PostgreSQL 15** | 承载 `uqp_gateway`（配置库）与 `trino_rg`（Trino 集群兜底资源组库），支持 `sslmode` |
| **Redis** | 主备高可用单入口（VIP / Proxy），淘汰策略 **`noeviction`**；Key 与 Lua 均带 Cluster Hash Tag `{}`，仅分析网关与 `uqp-usage-meter` 使用 |
| **Kafka** | 承载 `uqp-audit-gateway` / `uqp-audit-trino` / `uqp-audit-adapter` 审计与完成记录，支持 `SASL_PLAINTEXT` 账号密码认证 |
| **企业外部系统（SPI）** | 收敛为 4 个网关边界 SPI（SSO 认证、HR 与表级权限、数据源目录、审计投递）及 Adapter 引擎驱动 SPI（`QueryEngineDriver`） |

---

## 文档导航

| 文档 | 内容 |
| --- | --- |
| [概要设计（HLD）](docs/unified-query-gateway-hld-v2.md) | 术语表、分层架构、身份认证、查询链路、租户与资源组治理、网站模式、审计与 SPI 边界 |
| [详细设计（LLD）](docs/unified-query-gateway-lld-v2.md) | 内核扩展点、双模式配置、Redis Lua 占位与计量、Adapter / Console / Parser / `bd-cli` 实现规约 |
| [开发与运维指南](uqp-platform/README.md) | 模块职责、构建部署、单元测试与 E2E、控制台登录、日常运维与排障 |
| [本机 K8s 部署与安全手册](uqp-platform/deploy/k8s-local/README.md) | `docker-desktop` 部署顺序、证书与密钥轮换、NetworkPolicy、指标告警与演示租户初始化 |

---

## 仓库结构

| 目录 | 说明 |
| --- | --- |
| `trino-gateway/` | 网关工程（基于开源 `trino-gateway`）：`gateway-ha` 代理内核扩展点 + `uqp-gateway-plugin` 平台模块 |
| `uqp-platform/uqp-console/` | 管理控制台后端（Javalin + Jdbi + Flyway PG15）与静态前端 UI |
| `uqp-platform/uqp-adapter/` | 执行代理（`spark-adapter` + `db-adapter`） |
| `uqp-platform/uqp-usage-meter/` | 异步用量计量服务 |
| `uqp-platform/uqp-sql-parser/` | 非 Trino SQL 解析服务（Python + sqlglot） |
| `uqp-platform/bd-cli/` | 基于官方 `trino-cli` 484 的增强命令行（支持 `--cid` 与 `--agent`） |
| `uqp-platform/deploy/k8s-local/` | 本机 Kubernetes（`docker-desktop`）清单、Dockerfile、构建部署与端到端测试脚本 |
| `docs/` | 概要设计（HLD）与详细设计（LLD） |
| `.agents/skills/` | 面向 Agent 的 CLI + Skill 工作流定义 |

---

## 本机快速启动（Docker Desktop Kubernetes）

前置条件：Windows PowerShell、Docker Desktop（开启 Kubernetes，`docker-desktop` 上下文）、Python 3、OpenSSL。详见 [开发与运维指南](uqp-platform/README.md)。

```powershell
cd uqp-platform\deploy\k8s-local\scripts

.\build.ps1                                                    # 构建全部 jar 与平台镜像（默认跑单测）
.\deploy.ps1                                                   # 生成密钥并按顺序部署全部服务
kubectl --context docker-desktop -n uqp port-forward svc/uqp-console 8443:8443  # 打开 https://localhost:8443/ui/
python .\seed-realistic-tenants.py                             # （可选）导入 7 个演示业务线租户
python .\verify-all-e2e.py --tenancy                           # 运行全量端到端验证（17 段）
```

默认模拟登录 Token：平台管理员 `person-vip`；导入演示租户后可用 `person-hisilicon`、`person-flagship`、`person-tablet`、`person-iot`、`person-nova`、`person-wearable`、`person-swe` 以对应租户管理员视角登录。
