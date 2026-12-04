# 统一多引擎查询平台（UQP / Unified Query Platform）

基于开源 `trino-gateway` 构建的企业级统一多引擎查询网关与治理平台：人工、调度作业、AI Agent 与网站应用通过标准 Trino 协议（及自研 `bd-cli`）统一查询 **Trino**、**Spark（Spark Connect）** 及扩展库（**MySQL / ClickHouse / Doris**）。认证、表级权限、租户配额、资源组限流、路由选路与审计全部收口在网关与控制台，底层引擎只信任网关签名并专注执行。

## Kubernetes 生产部署

1. 准备公共 PostgreSQL、Redis、Kafka、HMS、对象存储和企业权限服务，按租户配置 Spark Connect 池。[生产部署与企业接入手册](docs/production-deployment.md)
2. 在已有命名空间准备 ConfigMap 和 Secret，用五个发布镜像的 digest 填写 `release.json`，生成工作负载、Service、网络策略和中断预算。[K8s 安装目录与发布参数](uqp-platform/deploy/k8s-production/README.md#离线渲染)
3. 用目标集群的 server-side dry run 审核清单，再通过 GitOps 或 kubectl 发布，初始化拓扑并运行五引擎探针。[首次上线、验收与放量](docs/production-deployment.md#6-首次上线与放量)

Spark Connect 的 executor CPU 可通过外置 Driver listener 在线采集。每条查询结束后异步发 Kafka，下一轮归档即可从 Iceberg 查询，Connect 服务继续运行。生产 Connect 目标为 4.3.0。[采集配置与本地实测](uqp-platform/deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)

---

## 微服务分层架构（数据面与控制面分离）

### 1. 数据面（在线查询分层架构）

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["分析与智能体客户端\nbd-cli / JDBC / BI / 调度 / Agent"]
    W["网站与数据产品\n标准 Trino 协议"]
  end

  subgraph L2["L2 · 统一网关"]
    GW["分析网关\nuqp-gateway"]
    GWS["网站网关\nuqp-gateway-serving"]
  end

  subgraph L3["L3 · 引擎执行代理"]
    SPA["Spark 执行代理\nuqp-spark-adapter"]
    DBA["数据库代理 · 分析池\nuqp-db-adapter"]
    DBAS["数据库代理 · 网站池\nuqp-db-adapter"]
  end

  subgraph L4["L4 · 计算引擎与存储"]
    TR["Trino 集群"]
    SCS["Spark Connect"]
    DB1[("业务库 · 分析\nMySQL / CK / Doris")]
    DB2[("业务库 · 网站\nMySQL / CK / Doris")]
  end

  U --> GW
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1

  W --> GWS --> DBAS --> DB2
```

### 2. 控制面与旁路支撑架构

```mermaid
flowchart LR
  subgraph CP["控制面（配置与治理）"]
    ADM["平台 / 租户管理员"] --> CON["管理控制台\nuqp-console"]
    CON --> PG[("配置与规则库\nPostgreSQL")]
    PG -.->|配置热同步| GWA["分析网关 / Trino"]
    CON -.->|只读快照 / 凭据| GWS2["网站网关 / 数据库代理"]
  end

  subgraph GOV["分析网关在线依赖（网站网关不依赖）"]
    GW2["分析网关\nuqp-gateway"] --> ENT["企业身份与权限\nSSO · HR · 权限中心"]
    GW2 --> SP["SQL 解析服务\nuqp-sql-parser"]
    GW2 --> RD1[("并发与用量\nRedis")]
  end

  subgraph AP["异步计量与审计面（旁路解耦）"]
    SRC["网关 / 引擎 / 代理"] -.-> KF[["消息总线\nKafka"]]
    KF --> UM["异步计量服务\nuqp-usage-meter"] --> RD2[("用量写回\nRedis")]
    KF --> LAKE[("审计湖表\n数据平台")]
  end
```

- **控制面 → 数据面**：PG 15 配置表供 `uqp-gateway` 10s 热重载、`trino_rg` 供 Trino 1s 重读；`uqp-console` 向 `uqp-gateway-serving` 提供 30s 只读快照（本地 PVC 兜底）并向 `db-adapter` 提供加密凭据；仅 `uqp-gateway` 调用企业 SPI 验签与查表权限。
- **数据面内部**：实线为在线查询热路径，分析链路与网站链路物理隔离（网站查询湖表时按需直连 Trino，不经过 Redis 与配置库）。
- **数据面 → 异步面**：网关 / Trino / Adapter 异步投递审计与完成事件到 Kafka；仅 `uqp-gateway` 与 `uqp-usage-meter` 读写 Redis。

---

## 微服务分层清单

| 平面 | 层级 | 服务 / 组件 | 部署形态 | 端口 / 协议 | 核心职责 | 关键依赖 |
| --- | --- | --- | --- | --- | --- | --- |
| **数据面** | L1 客户端接入 | `bd-cli` | 客户端二进制 | HTTPS（Trino 协议） | 内置平台 CA，`--cid` 切换数据源，支持人工 REPL、本地 SQLite 历史/书签与 `--agent` 只读截断溢写 | `uqp-gateway` |
| **数据面** | L2 统一网关（分析） | `uqp-gateway` | 无状态 Deployment | `8443` HTTPS / `9404` Metrics | 分析/调度/Agent 唯一入口：认证、表级权限、租户与资源组限流、Redis 占位、流式零拷贝翻页（4KB 窥探释放）、转发签名、审计投递 | PG 15、Redis、Kafka、`uqp-sql-parser`、企业 SPI |
| **数据面** | L2 统一网关（解析） | `uqp-sql-parser` | 无状态 Deployment | `8090` HTTP（Python + sqlglot） | 仅服务分析网关的非 Trino SQL（Spark / MySQL / Doris / ClickHouse）：抽表、判读写、拒多语句与非法注释 | 无外部状态 |
| **数据面** | L2 统一网关（网站） | `uqp-gateway-serving` | 无状态 Deployment（同镜像 + 快照 PVC） | `8443` HTTPS / `9404` Metrics | 网站/看板独立入口：零配置库、零 Redis、不调解析服务；校验服务账号、数据源白名单与只读后直接透传 | `uqp-console`（30s 快照 + PVC 兜底）、Kafka |
| **数据面** | L3 执行代理 | `uqp-spark-adapter` | Headless StatefulSet | `8080` HTTP（Trino 协议外壳） | 验网关签名，将 Trino 协议转为 Spark Connect 调用在 SCS 执行，支持平滑排空与完成审计 | Spark Connect（SCS）、Kafka |
| **数据面** | L3 执行代理 | `uqp-db-adapter`（分析池 / 网站池） | Headless StatefulSet（物理分池） | `8080` HTTP（Trino 协议外壳） | 验网关签名，执行 MySQL/ClickHouse/Doris 查询并护库（超时、行数、字节、单库并发），按池隔离连接数 | `uqp-console`（凭据缓存）、业务库、Kafka |
| **控制面** | 旁路管理与下发 | `uqp-console` | 无状态 Deployment | `8443` HTTPS（Web UI + REST API） | 管理数据源目录与加密凭据、租户/资源组/分组规则/临时提额、服务账号与 Token、Trino 兜底树；向网站网关与 `db-adapter` 提供内部只读接口 | PG 15（`uqp_gateway`、`trino_rg`）、`uqp-gateway`、企业 SSO/HR/权限 |
| **异步计量面** | 旁路计账与兜底 | `uqp-usage-meter` | 无状态 Deployment | `8081` HTTP（`/livez` `/metrics`） | 消费 Kafka 后端完成记录：兜底释放未释放占位，按 `queryId` 幂等累加 1d/7d 组级与账号级用量 | Kafka、Redis |
| **异步计量面** | 长期用量明细 | `uqp-usage-archive`、`uqp-usage-receipts` | CronJob、无状态 Deployment | 收据经内部 HTTPS 入口 | 按查询记录五种引擎的输入、输出与计算指标，区分引擎资源和在线配额，支持按原生引擎日志补齐和 S3 收据重放 | 公共 Kafka、Hive Metastore、S3；[部署和补录](uqp-platform/deploy/usage-archive/README.md) |

---

## 一次查询的完整流程

### 分析查询链路（`uqp-gateway`）

```mermaid
sequenceDiagram
  autonumber
  actor C as 客户端
  participant GW as 分析网关
  participant EXT as 解析 / 权限 / Redis
  participant BE as 后端引擎 (Trino / Adapter)
  participant KF as Kafka → 计量服务

  rect rgb(245, 248, 255)
    note over C,EXT: 阶段 1 · 提交准入与治理（仅提交时执行一次）
    C->>GW: 提交 SQL（Token + 数据源 cid / catalog）
    GW->>GW: 路径白名单 + Token 认证 + 网段校验
    GW->>EXT: 解析 SQL 抽表（Trino 内置 / 非 Trino 调解析服务）
    GW->>EXT: 表级读写权限校验（权限中心 SPI）
    GW->>GW: 定租户 → 租户内匹配分组规则 → 得资源组与临时提额
    GW->>EXT: Redis 占并发槽（资源组 → 租户 → Spark 池）+ 查 1d/7d 用量
  end

  rect rgb(245, 255, 248)
    note over GW,BE: 阶段 2 · 签名转发与绑定查询号
    GW->>BE: 清洗请求头 + 注入平台标签与单查询上限 + 网关 JWT 签名转发
    BE-->>GW: 校验网关公钥，启动执行并返回 queryId 与下一页地址
    GW->>EXT: 将临时占位绑定为正式 queryId（单页直返则当场释放）
    GW--)KF: 异步投递 SUBMITTED 审计记录
    GW-->>C: 返回初始响应
  end

  rect rgb(255, 250, 240)
    note over C,BE: 阶段 3 · 流式拉取结果与占位释放
    loop 持续拉取直到终态或客户端取消
      C->>GW: 拉取结果页 / 取消查询
      GW->>BE: 按 queryId 粘性路由回原 Trino 集群或原 Adapter 实例
      BE-->>GW: 流式返回结果页
      GW-->>C: 零拷贝流式透传（仅窥探响应头 4KB 判断终态）
      alt 仍有后续结果页
        GW--)EXT: 去抖续期占位（每查询最多每分钟一次）
      else 已到终态或已取消
        GW--)EXT: 当场释放 Redis 并发占位（不依赖 Kafka 延迟）
      end
    end
  end

  rect rgb(250, 245, 255)
    note over BE,KF: 阶段 4 · 异步完成审计与精准用量入账
    BE--)KF: 查询结束，发送完成记录（含 CPU / 耗时）
    KF->>EXT: 异步计量服务兜底释放残留占位 + 按 queryId 幂等累加 1d/7d 用量
  end
```

- **元数据短路**：`SHOW CATALOGS` / `USE` 网关直接应答；`SHOW` / `DESCRIBE` / `information_schema` / `system.jdbc` 等结构探测不检表权限、也不占并发槽。
- **确定性兜底边界**：表权限校验为 **Fail-Closed**（缺权限回 `403`，权限服务不可用回 `503`）；Redis 限流为 **Fail-Open**（Redis 故障放行并记告警指标，不阻塞在线查数）；配额满回 `429`。
- **后端只信网关**：网关剔除客户端伪造的路由头与转发头，覆盖平台标签与会话上限后以网关私钥 JWT 转发；Trino 与 Adapter 只验网关公钥，拒绝绕过网关直连。
- **控制面热生效**：所有配置在 `uqp-console` 在线调整，分析网关 10s–30s、网站网关 30s、Trino 兜底树 1s 热生效，无需重启。

### 网站查询链路（`uqp-gateway-serving`）

与分析网关同代码、物理彻底隔离：**不连配置库、不连 Redis、不调 SQL 解析服务与企业目录**。仅凭 `uqp-console` 每 30 秒同步的只读快照（本地 PVC 兜底）执行 **服务账号 JWT 验签 → 数据源 `cid` 白名单 → 只读检查 → 护库上限 → 签名透传 + 异步审计**；分析侧任何组件故障都不影响网站 SLA。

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
| [Kubernetes 生产部署](docs/production-deployment.md) | 公共中间件、权限与租户对接、Spark 池安装、灰度、扩缩容和回滚 |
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
| `uqp-platform/deploy/k8s-production/` | 生产清单渲染、拓扑初始化、镜像移交及五引擎上线验收 |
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
