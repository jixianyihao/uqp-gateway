# UQP 架构与查询链路

客户端以 Trino 协议访问网关。网关根据 `cid` 或 catalog 选择执行端，也决定本次请求的身份、权限和限额。分析网关和网站网关使用同一镜像，独立部署。下文说明当前发布清单和代码的行为。需求、设计原则和接口规约分别保留在[需求说明](../requirements.md)、[概要设计](../unified-query-gateway-hld.md)和[详细设计](../unified-query-gateway-lld.md)。

## 微服务分层架构（数据面与控制面分离）

### 1. 数据面（在线查询分层架构）

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["分析客户端<br/>bd-cli / JDBC / BI / 调度 / Agent"]
    W["网站与数据产品<br/>标准 Trino 协议"]
  end
  subgraph L2["L2 · 统一网关"]
    GW["分析网关<br/>uqp-gateway"]
    GWS["网站网关<br/>uqp-gateway-serving"]
  end
  subgraph L3["L3 · 执行代理"]
    SPA["Spark Adapter"]
    DBA["分析 DB Adapter"]
    DBAS["网站 DB Adapter"]
  end
  subgraph L4["L4 · 计算引擎与存储"]
    TR["Trino 协调器"]
    SCS["租户 Spark Connect 池"]
    DB1[("分析数据源<br/>MySQL / ClickHouse / Doris")]
    DB2[("网站数据源<br/>MySQL / ClickHouse / Doris")]
  end
  U --> GW
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1
  W --> GWS --> DBAS --> DB2
  GWS -->|已授权的 Trino 数据源| TR
```

客户端的 `SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列。在同一个会话内执行 `USE catalog.schema` 即可切换。Spark 由 Adapter 连接对应的租户池。网站查询使用独立的 DB Adapter 和数据库账号。

### 2. 控制面与旁路支撑架构

```mermaid
flowchart LR
  subgraph CP["控制面"]
    ADM["平台 / 租户管理员"] --> CON["uqp-console"]
    CON --> PG[("PostgreSQL<br/>配置 / 数据源凭据 / 资源组")]
    PG -.->|配置热加载| GWA["分析网关 / Trino"]
    CON -.->|只读快照| GWS["网站网关"]
    CON -.->|数据源凭据| DBA["DB Adapter"]
  end
  subgraph GOV["分析查询准入"]
    G["分析网关"] --> ENT["企业 SSO / HR / 表权限"]
    G --> SP["uqp-sql-parser"]
    G --> RD[("Redis<br/>配额与在线用量")]
  end
  subgraph AP["异步计量与审计"]
    SRC["网关 / Trino / Adapter"] -.-> KF[["Kafka"]]
    SC["Spark Connect Driver"] -.->|可选 stage CPU 主题| KF
    KF --> UM["uqp-usage-meter"] --> RD
    KF --> AR["uqp-usage-archive"] --> LAKE[("Iceberg / S3")]
  end
```

分析网关从 PostgreSQL 重读治理配置，清单的刷新间隔为 10 秒。网站网关每 30 秒向 Console 拉取只读快照。Trino 从自己的资源组配置库重读兜底树，刷新间隔由协调器配置，设计示例为 1 秒。分析查询走企业身份和权限接口，网站查询凭已加载的快照授权。

## 微服务分层清单

| 平面 | 组件和部署形态 | 接口 | 职责和依赖 |
| --- | --- | --- | --- |
| 客户端 | `bd-cli`，基于 trino-cli 484 | HTTPS，Trino 协议 | 支持 `--cid`、交互式 SQL、本地 SQLite 历史与书签，以及 `--agent` 的只读模式和超限结果写文件。生产发行包使用现场信任配置，如 `BD_CLI_CA_FILE` 或 `--truststore-path`。 |
| 分析入口 | `uqp-gateway` Deployment | HTTPS 8443，指标 9404 | 验证请求、查表权限、匹配租户与资源组、在 Redis 占位，签名转发、分页和发审计事件。依赖 PG、Redis、Kafka、解析服务和企业 SPI。 |
| SQL 解析 | `uqp-sql-parser` Deployment | HTTP 8090 | 为分析网关解析 Spark、MySQL、Doris、ClickHouse 方言，抽取表与读写动作，处理多语句和非法注释。使用 Python 与 sqlglot。 |
| 网站入口 | `uqp-gateway-serving` Deployment | HTTPS 8443，指标 9404 | 校验服务账号、CID 白名单及只读规则，签名转发查询，向 Kafka 发审计。每个 Pod 独立缓存 Console 快照，仅凭查询号内的启动标识和组内 Headless 实例发现定位 Adapter 游标（不依赖 Redis）。 |
| Spark 执行 | `uqp-spark-adapter` Deployment 和 Headless Service | HTTP 8080，Trino 协议 | 验证网关签名，在租户的 Spark Connect 池执行。原 Adapter 持有会话和待取页，完成事件发 Kafka（不依赖 Redis）。 |
| 数据库执行 | 分析与网站两个独立的 `uqp-db-adapter` Deployment，各有 Headless Service | HTTP 8080，Trino 协议 | 从 Console 取凭据，以 JDBC 查询 MySQL、ClickHouse、Doris。原 Adapter 保留游标，两池分别限制连接、超时、行数和字节数（不依赖 Redis）。 |
| 控制面 | `uqp-console` Deployment | HTTPS 8443，Web UI / REST | 在 PG 保存数据源与加密凭据、租户、资源组、分组规则、临时提额、服务账号及 token。管理 Trino 资源组兜底树，对接企业目录并向网站网关、DB Adapter 发布配置。 |
| 在线计量 | `uqp-usage-meter` Deployment | HTTP 8081，`/livez`、`/readyz`、`/metrics` | 消费后端完成事件，释放残留的并发占位，按查询 ID 去重，在 Redis 累加一天和七天窗口内的账号与组级用量。 |
| 历史明细 | `uqp-usage-archive`，可选 CronJob | Kafka → Iceberg | 从公共 Kafka 批量写入各引擎可观测的输入、输出和计算指标，使用外部 Hive Metastore 和 S3。原生引擎日志可补齐部分指标。使用独立收据的环境另部署 HTTPS 接收器 `uqp-usage-receipts`。 [指标与部署](../../uqp-platform/deploy/usage-archive/README.md) |

## 一次查询的完整流程

### 分析查询链路（`uqp-gateway`）

```mermaid
sequenceDiagram
  autonumber
  actor C as 客户端
  participant GW as 分析网关
  participant EXT as 解析 / 企业权限
  participant RD as Redis
  participant BE as Trino 协调器 / Adapter
  participant KF as Kafka
  participant M as 用量计量服务
  rect rgb(245,248,255)
    Note over C,RD: 提交准入
    C->>GW: 提交 SQL、入口 token 和 cid / catalog
    GW->>GW: 校验路径、身份与来源网段
    GW->>EXT: 解析 SQL、逐表检查读写权限
    GW->>GW: 匹配租户、资源组、临时提额
    GW->>RD: 检查适用的并发槽及一天 / 七天用量
  end
  rect rgb(245,255,248)
    Note over GW,BE: 签名转发
    GW->>BE: 清洗头部，注入平台标签、查询限额和转发 JWT
    BE-->>GW: 校验签名后返回 queryId 和初始页
    GW->>RD: 绑定正式 queryId，单页终态可立即释放
    GW--)KF: 异步发送 SUBMITTED
    GW-->>C: 返回初始页及可用的 nextUri
  end
  rect rgb(255,250,240)
    Note over C,BE: 取页与取消
    loop 拉取直至终态或取消
      C->>GW: 取页或取消
      GW->>BE: 按原 Trino 集群或已验证的 Adapter 启动标识取页
      BE-->>GW: 返回结果
      GW-->>C: 流式返回结果
      alt 有下一页
        GW--)RD: 限频续租
      else 识别到终态或取消
        GW--)RD: 释放并发占位
      end
    end
  end
  rect rgb(250,245,255)
    Note over BE,M: 后端完成后的异步计量
    BE--)KF: 发完成记录及可观察的用量
    KF->>M: 消费完成记录
    M->>RD: 去重计量并兜底释放占位
  end
```

- **元数据。** 网关直接应答 `SHOW CATALOGS` 和 `USE`。识别为纯元数据的 `SHOW`、`DESCRIBE`、`information_schema` 和 `system.jdbc` 等探测可跳过业务表授权及并发占位。
- **配额和权限。** 缺少表权限时返回 403，权限服务不可用且无有效授权缓存时返回 503。分析查询先使用租户共享额度，包括账号留空的临时提额。共享已满时，有具名授权的账号可以使用自己的专属名额。可用名额耗尽返回 429。启用过此授权的租户和引擎无法确认 Redis 占位时返回 503，其余分析查询沿用配额故障降级策略。[配置和发布顺序](../production-deployment.md#给租户或指定账号临时增加并发)
- **转发身份。** 网关清除客户端提供的内部路由头，覆盖平台标签和上限，签发含账号的下游 JWT。Adapter 验证签名。Trino 需要现场配置转发验签。租户 Spark Connect 另以池 token、TLS 和网络策略限制可访问的 Adapter。
- **分页和配额释放。** 网关查看分页 JSON 正文起始至多 4 KiB，判断有无 `nextUri` 并流式转发。每个网关实例会对同一查询的成功续租去重 55 秒，减少连续翻页时的 Redis 请求。未能及时释放的占位还可由完成事件清理。
- **查询归属。** Spark 和 DB Adapter 在签发查询号时直接嵌入进程本次启动标识 `bootId` 与组标识 `groupSlug`（`uqpa<bootId><nonce>z<groupSlug>z`），不写 Redis。分析和网站网关凭查询号内的 `bootId` 与 `groupSlug`，通过已配置 Adapter 组的 Headless DNS 和实例 `/livez` 定位原进程，取页或取消都回到原实例。对从未见过的新 Pod `bootId`，网关保留 8 秒 DNS 传播宽限期（期间返回可重试的 `503`），避免滚动扩容时误判 `410`。旧版查询号在迁移期间沿原组和副本序号路径取页。
- **结果与故障。** JDBC 连接和结果集、Spark Connect 的客户端会话和结果迭代器、有界行缓冲以及可重试的最近一页都留在执行进程。原进程丢失后，平台结束该查询的取页，客户端判断 SQL 可安全再执行时才重新提交。网关和 Adapter 均不自动重跑 SQL。 [会话实现](../../uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/QuerySession.java) · [生产副本与维护](../../uqp-platform/deploy/k8s-production/README.md#副本与维护)

### 网站查询链路（`uqp-gateway-serving`）

网站通过独立入口提交标准 Trino 请求。网关从已加载的配置中校验服务账号 JWT、CID 白名单和只读约束，应用护库上限，然后签名转发并异步发送审计。网站网关不连配置库也不依赖 Redis，跳过分析侧的 Redis 配额；网站 Adapter 查询与分析 Adapter 查询使用相同的 `queryId`（`bootId` + `groupSlug`）与 Headless `/livez` 路由及故障恢复规则。生产清单为每个网站网关 Pod 分配 64 MiB 的 `emptyDir`。同一 Pod 内进程重启可复用缓存，替换成新 Pod 时需从 Console 取得有效快照。 [网络与缓存](../../uqp-platform/deploy/k8s-production/README.md#网络与缓存)

## 基础设施与企业集成契约

| 依赖 | 生产接入约定 |
| --- | --- |
| PostgreSQL 15 | 承载 UQP 配置和 Trino 资源组数据库，按用途授权，配置现场需要的 JDBC TLS 验证。 |
| Redis | 公共 Redis 提供单个可写端点，采用主从高可用和 `noeviction`。仅分析网关（`uqp-gateway`）与在线计量器（`uqp-usage-meter`）连接 Redis，用于配额占位、一天/七天用量窗口和去重键；网站网关与三个 Adapter 池均不连接 Redis。 |
| Kafka | 网关、Trino、Adapter 分别向审计主题发事件。采集 Spark stage CPU 时另用专用主题。生产凭据、TLS/SASL 和主题 ACL 由公共 Kafka 提供。 |
| HMS 与对象存储 | Spark 与可选归档作业通过 Hive Metastore 访问 Iceberg 元数据，按租户、环境和用途授予 S3 bucket / prefix 权限。 |
| 企业系统与引擎驱动 | SSO、HR/表权限、数据源目录、审计投递通过四个网关边界 SPI 接入。执行代理通过 `QueryEngineDriver` 对接引擎。 |

公共资源申请、租户映射、Spark 池凭据和目标集群验收步骤见[生产部署与企业接入手册](../production-deployment.md)。

## 仓库结构

| 位置 | 职责 |
| --- | --- |
| [trino-gateway](../../trino-gateway) | 网关代理内核 `gateway-ha` 与平台插件 `uqp-gateway-plugin`。 |
| [uqp-console](../../uqp-platform/uqp-console) | 管理 API、静态 UI 与配置库迁移。 |
| [uqp-adapter](../../uqp-platform/uqp-adapter) | Spark Connect 和 JDBC 执行代理共用的协议与分页实现。 |
| [uqp-usage-meter](../../uqp-platform/uqp-usage-meter) | Kafka 完成事件与 Redis 在线计量。 |
| [uqp-sql-parser](../../uqp-platform/uqp-sql-parser) | 非 Trino SQL 方言解析。 |
| [bd-cli](../../uqp-platform/bd-cli) · [Agent 查询 skill](../../.agents/skills/uqp-query/SKILL.md) | 命令行与 Agent 的查询工作流。 |
| [uqp-spark-stage-listener](../../uqp-platform/uqp-spark-stage-listener) · [usage-archive](../../uqp-platform/deploy/usage-archive) | Spark Driver 端的 CPU 采集和长期用量明细归档。 |
| [k8s-production](../../uqp-platform/deploy/k8s-production) · [k8s-local](../../uqp-platform/deploy/k8s-local) | 生产 Helm、拓扑初始化与验收，以及独立的本机开发环境。 |
| [文档目录](../README.md) | 部署、设计、维护手册和历次验收记录。 |
