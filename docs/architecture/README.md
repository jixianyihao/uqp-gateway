# UQP 架构与查询链路

客户端通过标准 Trino 协议访问统一查询网关。网关根据 `cid` 或 catalog 选择执行端，完成身份与表权限检查、租户配额控制和流式转发。本文给出运行组件和调用时序。业务目标见[需求说明](../requirements.md)，治理术语见[概念与流程](../concepts.md)，接口和故障行为见[系统设计](../unified-query-gateway-design.md)。

## 微服务分层架构（数据面与控制面分离）

### 1. 数据面（查询执行分层架构）

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["统一查询客户端<br/>bd-cli / JDBC / BI / 调度 / Agent"]
  end
  subgraph L2["L2 · 统一查询网关"]
    GW["查询网关<br/>uqp-gateway"]
  end
  subgraph L3["L3 · Proxy 组（零 Redis）"]
    SPA["Spark Proxy<br/>uqp-spark-adapter"]
    DBA["DB Proxy<br/>uqp-db-adapter"]
  end
  subgraph L4["L4 · 现场已有的计算引擎与数据源"]
    TR["Trino Engine"]
    SCS["Spark Engine<br/>(Spark Connect)"]
    DB1[("直连业务库<br/>MySQL / ClickHouse / Doris")]
  end
  U --> GW
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1
```

客户端的 `SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列。在同一个会话内执行 `USE catalog.schema` 即可切换。Spark 查询经 Spark Proxy 连接资源组指定的 Spark Engine；MySQL / ClickHouse / Doris 经数据源绑定的 DB Proxy 直连执行。

### 2. 控制面与旁路支撑架构

```mermaid
flowchart LR
  subgraph CP["控制面（零 K8s RBAC）"]
    ADM["平台 / 租户管理员"] --> CON["uqp-console"]
    CON --> PG[("PostgreSQL 15<br/>配置 / 加密凭据 / 资源组")]
    PG -.->|配置热加载| GWA["查询网关 / Trino Engine"]
    CON -.->|数据源凭据| DBA["DB Proxy"]
  end
  subgraph GOV["查询准入与治理"]
    G["查询网关"] --> ENT["企业 SSO / HR / 表权限"]
    G --> SP["uqp-sql-parser"]
    G --> RD[("自建 Redis Sentinel<br/>uqp-redis · 1主2从 无PVC<br/>配额占位与实时用量")]
  end
  subgraph AP["异步计量与审计"]
    SRC["网关 / Trino Engine / Proxy 组"] -.-> KF[["Kafka"]]
    SC["Spark Connect Driver"] -.->|可选 stage CPU 主题| KF
    KF --> UM["uqp-usage-meter"] --> RD
    KF --> AR["uqp-usage-archive"] --> LAKE[("Iceberg / S3")]
  end
```

查询网关从 PostgreSQL 热加载治理配置（清单默认刷新间隔 10 秒）。Trino Engine 从底层 Trino 原生资源组配置库读取保护上限（刷新间隔 1 秒）。查询请求统一通过企业身份和权限接口校验。

## 微服务分层清单

| 平面 | 组件和部署形态 | 接口 | 职责和依赖 |
| --- | --- | --- | --- |
| 客户端 | `bd-cli`，基于 trino-cli 484 | HTTPS，Trino 协议 | 支持 `--cid`、交互式 SQL、本地 SQLite 历史与书签，以及 `--agent` 的只读模式和超限结果写文件。生产发行包使用现场信任配置，如 `BD_CLI_CA_FILE` 或 `--truststore-path`。 |
| 查询网关 | `uqp-gateway` Deployment | HTTPS 8443，指标 9404 | 验证请求、查表权限、匹配租户与资源组、在 Redis 占位，签名转发、分页和发审计事件。依赖 PG、Redis、Kafka、解析服务和企业 SPI。 |
| SQL 解析 | `uqp-sql-parser` Deployment | HTTP 8090 | 为网关解析 Spark、MySQL、Doris、ClickHouse 方言，抽取表与读写动作，处理多语句和非法注释。使用 Python 与 sqlglot。 |
| Spark Proxy | `uqp-spark-adapter` Deployment 和 Headless Service | HTTP 8080，Trino 协议 | 验证网关签名，在对应的 Spark Engine（Spark Connect）执行。原 Spark Proxy 实例持有会话和待取页，完成事件发 Kafka（不依赖 Redis）。 |
| DB Proxy | `uqp-db-adapter` Deployment 和 Headless Service | HTTP 8080，Trino 协议 | 从 Console 取凭据，以 JDBC 查询 MySQL、ClickHouse、Doris。原 DB Proxy 实例保留游标，按直连库保护规则与单实例并发上限限制连接、超时、行数和字节数（不依赖 Redis）。 |
| 控制面 | `uqp-console` Deployment | HTTPS 8443，Web UI / REST | 在 PG 保存数据源与加密凭据、租户、资源组、分组规则、临时提额、服务账号及 token。管理 Trino Engine 保护上限（底层写入 Trino 原生资源组），对接企业目录并向 DB Proxy 发布加密凭据。 |
| 实时计量 | `uqp-usage-meter` Deployment | HTTP 8081，`/livez`、`/readyz`、`/metrics` | 消费后端完成事件，释放残留的并发占位，按查询 ID 去重，在 Redis 累加一天和七天窗口内的账号与组级用量。 |
| 历史明细 | `uqp-usage-archive`，可选 CronJob | Kafka → Iceberg | 从公共 Kafka 批量写入各引擎可观测的输入、输出和计算指标，使用外部 Hive Metastore 和 S3。原生引擎日志可补齐部分指标。使用独立收据的环境另部署 HTTPS 接收器 `uqp-usage-receipts`。 [指标与部署](../../uqp-platform/deploy/usage-archive/README.md) |

## 一次查询的完整流程

<a id="分析查询链路uqp-gateway"></a>
### 统一查询链路（`uqp-gateway`）

```mermaid
sequenceDiagram
  autonumber
  actor C as 客户端
  participant GW as 查询网关
  participant EXT as 解析 / 企业权限
  participant RD as Redis
  participant BE as Trino Engine / Proxy 组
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
      GW->>BE: 按原 Trino Engine 或已验证的 Proxy 实例启动标识取页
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
- **配额和权限。** 缺少表权限返回 403，权限服务不可用且无有效授权缓存时返回 503。查询先使用租户共享额度，再按账号匹配额外并发，额度用尽返回 429。生产配置下，网关获得至少一个 Redis 副本对占位写入的确认后才放行，需要占位且无法确认的新查询返回 503。[配额与临时提额](../concepts.md#7-提额与审批) · [Redis 故障与恢复](../redis-sentinel-production.md)
- **转发身份。** 网关清除客户端提供的内部路由头，覆盖平台标签和上限，签发含账号的下游 JWT。Proxy 组验证签名。Trino Engine 需要现场配置转发验签。Spark Engine（Spark Connect）另以池 token、TLS 和网络策略限制可访问的 Spark Proxy。
- **取页、取消和释放。** 网关把分页和取消请求交回原执行端，流式转发结果并续租占位。遇到终态或取消时释放占位，完成事件可兜底清理。Spark 和 DB Proxy 的游标、会话与可重试页保存在执行进程内。该进程退出时，客户端根据 SQL 判断能否重新提交。[查询归属协议与失败状态](../unified-query-gateway-design.md#proxy-page-ownership) · [生产副本与维护](../../uqp-platform/deploy/k8s-production/README.md#副本与维护)

<a id="在线入口查询链路uqp-gateway-serving"></a>
<details>
<summary><strong>高级扩展：独立在线只读入口模式（uqp-gateway-serving，按需启用）</strong></summary>

当部分服务端应用需要与主查询网关物理隔离、且零 PostgreSQL / 零 Redis 依赖的轻量只读链路时，可通过同一网关镜像以 `uqp.mode=serving` 额外部署 `uqp-gateway-serving` 与可选只读 `uqp-db-adapter-serving`：

- 在线网关约每 30 秒向 Console 拉取只读快照并在本地缓存（默认每 Pod 分配 64 MiB `emptyDir`，支持 Helm `servingSnapshotCache` 挂载持久化 PVC）。
- 仅校验 `SERVING` 服务账号 JWT、独占网关门禁（若启用）、CID 白名单与词法只读硬拦截，应用全局直连库保护规则后签名转发并异步审计；不连配置库与 Redis，跳过租户/资源组配额与占位。
- 取页、取消与分析入口采用相同的查询归属协议。控制台各页面的「高级选项」提供在线入口设置。[网络与缓存](../../uqp-platform/deploy/k8s-production/README.md#网络与缓存)

</details>

### 转发热路径性能与缓存机制

为保证高并发提交与大数据量翻页的极低代理开销，网关与 Proxy 组在数据面全链路消除重复计算：

| 阶段 | 热路径机制 |
| --- | --- |
| **认证与网段** | 网关按 `kid` 预建 `JWTVerifier` 并缓存已验签服务账号 JWT（命中仍实时检查过期、公钥轮换、快照吊销与网段）；Proxy 组（`GatewayKeyStore`）同步缓存转发 JWT 验签结果；`CidrMatcher` 缓存不可变字节掩码。 |
| **请求体与响应** | `MultiReadHttpServletRequest` 直接复用已解码 SQL 字符串；`ProxyUtils` 未开启请求分析器时跳过重读与小写扫描；提交响应 JSON 单次解析并共享 `queryId`。 |
| **SQL 解析** | 非 Trino 查询经词法预检完全跳过 Trino ANTLR4；Trino（分析/在线双入口）与外置解析器均内置 100,000 条有界解析缓存并复用单次 `SHA-256`；在线入口词法守卫单遍折叠空白并在 `SELECT` 时跳过 `topLevelWords`。 |
| **路由与匹配** | `ResourceGroupMatcher` 按快照引用预索引租户规则（含预解析时间窗）、默认组与临时提额；动态 Trino 路由在 `OFF` 时零拷贝短路；在线入口按快照引用缓存单 Trino 协调器检查。 |
| **翻页与透传** | 分页路径经无正则单遍扫描校验并提取 `queryId`；虚拟线程 4 KiB 流头窥探 + 32 KiB 零缓冲透传，续租 55 秒去重。 |

## 基础设施与企业集成契约

生产使用现场提供的 PostgreSQL、Kafka、Trino、Spark Connect 及业务数据源。启用历史归档时，向数据平台申请已有 HMS 和对象存储的访问权限。UQP 团队发布网关、Proxy、应用服务及选用的归档作业，并按现场配置部署自建 Redis Sentinel。

| 依赖 | 生产接入约定 |
| --- | --- |
| PostgreSQL 15 | 承载 UQP 配置和 Trino 原生资源组库（存放 Trino Engine 保护上限），按用途授权，配置现场需要的 JDBC TLS 验证。 |
| 自建 Redis Sentinel | 同集群默认使用 `redis://`，跨集群使用 `rediss://`。共享及租户专属分析网关、Meter 分别使用数据账号和发现账号。生产配置启用副本确认。自建拓扑、容量、端口与托管 Redis 接入条件见[部署与恢复](../redis-sentinel-production.md)。 |
| Kafka | 网关、Trino Engine、Proxy 组分别向审计主题发事件。采集 Spark stage CPU 时另用专用主题。生产凭据、TLS/SASL 和主题 ACL 由公共 Kafka 提供。 |
| HMS 与对象存储 | Spark 与可选归档作业通过 Hive Metastore 访问 Iceberg 元数据，按租户、环境和用途授予 S3 bucket / prefix 权限。 |
| 企业系统与引擎驱动 | SSO、HR/表权限、数据源目录、审计投递通过四个网关边界 SPI 接入。执行代理通过 `QueryEngineDriver` 对接引擎。 |

公共资源申请、租户映射、Spark Engine 凭据和目标集群验收步骤见[生产部署与企业接入手册](../production-deployment.md)。

## 仓库结构

| 位置 | 职责 |
| --- | --- |
| [trino-gateway](../../trino-gateway) | 网关代理内核 `gateway-ha` 与平台插件 `uqp-gateway-plugin`。 |
| [uqp-console](../../uqp-platform/uqp-console) | 管理 API、静态 UI 与配置库迁移。 |
| [uqp-adapter](../../uqp-platform/uqp-adapter) | Spark Proxy 和 DB Proxy 共用的 Trino 协议与分页实现。 |
| [uqp-usage-meter](../../uqp-platform/uqp-usage-meter) | Kafka 完成事件与 Redis 在线计量。 |
| [uqp-sql-parser](../../uqp-platform/uqp-sql-parser) | 非 Trino SQL 方言解析。 |
| [bd-cli](../../uqp-platform/bd-cli) · [Agent 查询 skill](../../.agents/skills/uqp-query/SKILL.md) | 命令行与 Agent 的查询工作流。 |
| [uqp-spark-stage-listener](../../uqp-platform/uqp-spark-stage-listener) · [usage-archive](../../uqp-platform/deploy/usage-archive) | Spark Driver 端的 CPU 采集和长期用量明细归档。 |
| [k8s-production](../../uqp-platform/deploy/k8s-production) · [k8s-local](../../uqp-platform/deploy/k8s-local) | 生产 Helm、拓扑初始化与验收，以及独立的本机开发环境。 |
| [文档目录](../README.md) | 部署、设计、维护手册和历次验收记录。 |
