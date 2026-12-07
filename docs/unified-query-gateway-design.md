# 统一多引擎查询平台系统设计

## 0 总体架构与运行基线

分析网关为 Trino、Spark、MySQL、Doris 和 ClickHouse 提供统一的 Trino 协议入口。网关复用 Trino Gateway 的选路和转发，在独立插件中执行认证、授权、租户配额与路由护栏。在线入口使用相同网关镜像，以 Console 授权快照服务只读请求。[产品与治理边界](concepts.md#product-scope)

<a id="architecture-overview"></a>

### 数据面与控制面

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["分析查询客户端<br/>bd-cli / JDBC / BI / 调度 / Agent"]
    S["在线服务账号"]
  end
  subgraph L2["L2 · 统一查询网关"]
    GW["分析网关<br/>uqp-gateway"]
    SG["在线网关<br/>uqp-gateway-serving"]
  end
  subgraph L3["L3 · Proxy 组（零 Redis）"]
    SPA["Spark Proxy<br/>uqp-spark-adapter"]
    DBA["分析 DB Proxy<br/>uqp-db-adapter-analytic"]
    RO["只读 DB Proxy<br/>uqp-db-adapter-serving"]
  end
  subgraph L4["L4 · 现场已有的计算引擎与数据源"]
    TR["Trino Engine"]
    SCS["Spark Engine<br/>(Spark Connect)"]
    DB1[("直连业务库<br/>MySQL / ClickHouse / Doris")]
  end
  U --> GW
  S --> SG
  SG --> TR
  SG --> RO --> DB1
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1
```

`SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列。客户端用 `USE catalog.schema` 切换。在分析入口，资源组决定 Trino 路由组和 Spark Engine，数据源绑定具体 DB Proxy。在线只读入口从授权快照选择 Trino 或直连库，使用独立的服务账号和只读凭据。

```mermaid
flowchart LR
  subgraph CP["控制面（零 K8s RBAC）"]
    ADM["平台 / 租户管理员"] --> CON["uqp-console"]
    CON --> PG[("PostgreSQL 15<br/>配置 / 加密凭据 / 资源组")]
    CON -->|写引擎保护上限| RG[("Trino 原生资源组库")]
  end
  subgraph GOV["查询准入与治理"]
    G["分析网关"] --> ENT["企业 SSO / HR / 表权限"]
    G --> SP["uqp-sql-parser"]
    G --> RD[("自建 Redis Sentinel<br/>uqp-redis · 1主2从 无PVC<br/>配额占位与实时用量")]
  end
  subgraph AP["异步计量与审计"]
    SRC["网关 / Trino Engine / Proxy 组"] -.-> KF[["Kafka"]]
    SC["Spark Connect Driver"] -.->|可选 stage CPU 主题| KF
    KF --> UM["uqp-usage-meter"] --> RD
    KF --> AR["uqp-usage-archive（可选）"] --> LAKE[("Iceberg / S3")]
  end
  G -->|热加载治理配置| PG
  CON -->|调用管理接口| G
  SG["在线网关"] -->|拉取授权快照| CON
  DBA["DB Proxy"] -->|按数据源和用途取凭据| CON
  TR["Trino Engine"] -->|读取保护上限| RG
```

| 组件 | 接口与职责 |
| --- | --- |
| 分析网关、在线网关 | 生产 Helm 入口为 HTTPS 8443，指标为 HTTP 9404。分析网关向企业身份和表权限接口校验请求，只将非 Trino SQL 交给 Parser。在线网关约每 30 秒从 Console 拉取快照并缓存到本地。 |
| SQL Parser | HTTP 8090。用 sqlglot 分析 Spark、MySQL、Doris 和 ClickHouse 方言，提取表与读写动作。 |
| Spark、DB Proxy | 网关经各组的 Headless Service 定位实例，以 HTTP 8080 提交和取页。实例持有 Spark 会话或 JDBC 游标并验证网关签名。DB Proxy 从 Console 取得解密后的凭据。Spark Proxy 使用池令牌连接提供方的 Spark Connect，传输协议由连接配置决定。 |
| Console | HTTPS 8443。管理配置、租户、加密凭据和审批，将保护上限写入 Trino 原生资源组库。工作负载由 Helm 或 GitOps 管理，Console Pod 关闭 ServiceAccount Token 自动挂载。 |
| Meter、归档 | Meter 的健康和指标接口在 HTTP 8081。Meter 消费引擎完成事件，以查询 ID 去重并更新 Redis 在线用量。可选归档作业将完成事件写入 Iceberg，也可关联 Spark Driver 发出的 stage CPU 事件。[归档手册](../uqp-platform/deploy/usage-archive/README.md) |

<a id="external-dependencies"></a>

生产在应用命名空间发布 UQP 和独立的 Redis Sentinel。Redis 同集群默认使用明文，生产示例启用副本确认后，分析网关放行新占位、Meter 提交 Kafka 位点前都要取得至少一个 Redis 副本的确认。PostgreSQL、Kafka、企业身份接口、计算引擎和业务数据源由现场提供。启用归档时还需要已有 HMS 和对象存储。企业 SSO、HR 与表权限、数据源目录和审计投递由网关 SPI 对接，Proxy 通过 `QueryEngineDriver` 接入执行端。[生产发布](../uqp-platform/deploy/k8s-production/README.md#helm-发布)

<a id="component-sources"></a>

**代码与运行基线**

- 网关：基于开源 `trino-gateway`（基线 commit `878b2a4`，`pom.xml` 目标 **JDK 25**）按高内聚、低耦合原则开放清晰扩展点（§1.1），平台业务由独立 Maven 模块 `uqp-gateway-plugin` 实现；同一份镜像按 `uqp.mode` 分别以 **分析模式（`analytic`，分析网关 `uqp-gateway` 承接分析入口）** 与 **在线模式（`serving`，在线网关 `uqp-gateway-serving` 承接在线入口，使用 Console 快照授权、零 PG 依赖）** 运行。
- 后端引擎与代理：Trino 484（仅改配置）；`uqp-spark-adapter`（Spark Proxy）、`uqp-db-adapter`（DB Proxy）、`uqp-usage-meter`、`uqp-console`（服务端 Maven 模块以 Java 25 为编译与运行基线，控制台前端位于 `uqp-console/web/`，基于 React 19 + TypeScript + Vite 7 构建）；`uqp-sql-parser`（Python 3.12 + 锁定版本 `sqlglot`，仅分析入口非 Trino）；`bd-cli`（基于官方 `trino-cli` 484 源码二次开发，JDK 25 编译、字节码目标 Java 11）。[平台构建配置](../uqp-platform/pom.xml) · [CLI 构建配置](../uqp-platform/bd-cli/pom.xml)


网关内核和平台插件在 [trino-gateway](../trino-gateway)，Console、Adapter、Meter、解析器和 CLI 在 [uqp-platform](../uqp-platform)。[生产 Helm](../uqp-platform/deploy/k8s-production) 和[本机环境](../uqp-platform/deploy/k8s-local) 分别提供发布和联调入口。

---

## 1 `trino-gateway` 扩展点、镜像构建与双模式配置

<a id="gateway-extension-points"></a>

### 1.1 `trino-gateway` 扩展点（高内聚、低耦合）

在 `trino-gateway` 代理内核中开放以下清晰扩展点，平台业务逻辑收拢在独立模块 `uqp-gateway-plugin`，做到代理内核与平台治理彻底解耦：

| 上游文件与位置 | 扩展点与作用 |
|---|---|
| `HaGatewayLauncher.java`（`:115-119`） | 当 `haGatewayConfiguration.getDataStore() == null` 时跳过 `FlywayMigration.migrate(...)`，允许在线网关（`uqp-gateway-serving`）零配置库启动 |
| `BaseApp.java`（`:127`） | `dataStore == null` 时不向 Guice `toInstance(null)`（否则启动 NPE），改绑定空 `DataStoreConfiguration`（`queryHistoryEnabled=false, runMigrationsEnabled=false`） |
| `HaGatewayProviderModule.java`（`:83-113`） | ① 当 `dataStore == null` 时不初始化 `JdbcConnectionManager`/`Jdbi`/`HaGatewayManager`/`HaQueryHistoryManager`/`ActiveClusterMonitor`，改绑内存空实现（保证内置资源注入正常）；② 仅在显式配置客户端证书认证时绑定 `HttpServer.ClientCertificate.REQUESTED` |
| `ProxyServerModule.java`（`:42-50`） | 将 `ProxyRequestAuthenticator` 改为 Guice `OptionalBinder`，允许模块直接绑定自己的转发 JWT 签名器 |
| `RoutingTargetHandler.java`（`:79-135`） | ① 注入 `OptionalBinder<ProxyRequestInterceptor>`，在 `resolveRouting` 前调用 `beforeRoute(request)`，返回认证/治理后的请求头覆盖与直达目标后端；② 翻页 `queryId` 查不到原后端时显式抛 404，不回退默认组 |
| `ProxyRequestHandler.java` | 流式转发后端响应，在提交、取页、心跳和取消阶段通知平台拦截器。历史记录按路由目标及网关模式处理。上游入口和平台实现分别维护其契约。[转发处理器](../trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/ProxyRequestHandler.java) |

网关内核通过 `ProxyRequestInterceptor` 调用平台插件。[接口定义](../trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/extension/ProxyRequestInterceptor.java) · [UQP 实现](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)

| 时机 | 契约 |
| --- | --- |
| 路由前 | `beforeRoute` 返回的 `InterceptResult` 可指定直达目标或路由组、要覆盖和要删除的请求头，以及缺失查询归属时是否返回 404。 |
| 决定是否记录查询历史 | `shouldRecordQueryHistory` 按路由目标判定。Adapter 从查询号定位原进程，Trino 使用已有路由记录。在线模式不写配置库。 |
| 提交取得后端响应 | `onQuerySubmitted` 接收 HTTP 状态、可选的查询号和可选的 `hasNextUri`。后者区分仍需翻页、终态和结果未知。 |
| 提交没有取得后端响应 | 每次已放行的提交只触发一次提交结果回调。无健康后端、签名或连接失败、超时等情形走 `onQuerySubmitFailed`，清理临时占位并记录拒绝原因。 |
| 取页、心跳与取消 | `onPaginationHeadPeek` 报告页状态。成功的 HEAD 心跳触发 `onQueryHeartbeat`。后端确认取消整个查询时才触发 `onQueryCanceled`。占位处理见 §2.6。 |

**构建与镜像**：同一份镜像包含扩展后的 `gateway-ha`、平台模块 `uqp-gateway-plugin.jar`（模块入口 `io.trino.gateway.uqp.UqpGatewayModule`，遵循 `BaseApp.java:74-84` 仅声明单个 `(HaGatewayConfiguration)` 构造器；所有平台 JAX-RS 资源类放在 `io.trino.gateway.uqp.*` 包下，避免触发 `ResourceSecurityDynamicFeature.java:51-55` 对非 `io.trino.gateway.*` 包强制追加 `ManagementAuthorizationFilter`）与 `jmx_prometheus_javaagent.jar`；启动按挂载的 `/etc/trino-gateway/config.yaml`（`uqp.mode: analytic` 或 `serving`）切换运行形态。

### 1.2 分析网关配置（`uqp-gateway`）

`/etc/trino-gateway/config.yaml`（未列出取上游默认）：

```yaml
serverConfig:
  node.environment: prod
  http-server.http.enabled: false                     # 仅开内部 HTTPS 8443（ECDSA P-256 + TLS 1.3）
  http-server.https.enabled: true
  http-server.https.port: 8443
  http-server.https.keystore.path: /etc/uqp/tls/server.pem   # 来自 K8s Secret uqp-gateway-tls（5 年，§8.4）
  http-server.https.keystore.key: ${ENV:UQP_TLS_KEY_PASSWORD}
  http-server.process-forwarded: false                # 关闭信任客户端 X-Forwarded-*，同集群直连取真实 TCP 对端 IP
  http-server.threads.max: 1000
  http-server.max-request-header-size: 256kB          # 容纳 PREPARE 大头
  http-server.max-response-header-size: 256kB
  proxy.http-client.max-connections-per-server: 512   # 翻页长查询并发连接预留
  proxy.http-client.max-response-content-length: 16MB # 仅用于非流式请求（POST/INFO）
  proxy.http-client.request-buffer-size: 256kB
  proxy.http-client.response-buffer-size: 256kB
  monitor.http-client.connect-timeout: 5s
  monitor.http-client.request-timeout: 5s
  monitor.http-client.idle-timeout: 5s
  log.levels-file: /etc/uqp/log.properties
  # uqp.* 业务配置见 §2.8

dataStore:
  jdbcUrl: jdbc:postgresql://<配置库>:5432/uqp_gateway?sslmode=verify-full&connectTimeout=1&socketTimeout=3&tcpKeepAlive=true
  user: ${ENV:UQP_CONFIG_DB_USER}
  password: ${ENV:UQP_CONFIG_DB_PASSWORD}
  driver: org.postgresql.Driver
  maxPoolSize: 20
  queryHistoryEnabled: true
  queryHistoryHoursRetention: 8                       # DataStoreConfiguration.java:25（整数小时）；实际由 console 每 5 分钟分批清理 7h50m 前记录（§6.1）
  queryHistoryMaxQueryTextLength: 256                 # DataStoreConfiguration.java:26，仅留路由排障短摘要，完整 SQL 进受限审计表

writeBuffer:
  enabled: true
  maxCapacity: 5000                                   # WriteBufferConfiguration.java:23
  flushInterval: 200ms

databaseCache:
  enabled: true
  refreshAfterWrite: 5s                               # DatabaseCacheConfiguration.java:25

monitor:
  taskDelay: 10s                                      # MonitorConfiguration.java:26 默认 1m，须显式设为 10s

routing:
  defaultRoutingGroup: _none                          # 兜底不存在的组名
  unmatchedRequestFallbackEnabled: false              # 禁止未命中静默回退
  unavailableGroupFallbackEnabled: false              # 组内无健康后端直接回 503，不回退默认组（RoutingConfiguration.java:36）
  asyncTimeout: 2m
  forwardedHeadersEnabled: true                       # 自动写 X-Forwarded-Proto: https

requestAnalyzerConfig:
  analyzeRequest: false                               # 关闭上游内置重解析，由模块精确按引擎解析（§2.4）

clusterStatsConfiguration:
  monitorType: INFO_API                               # INFO_API 仅做无认证存活探测（ClusterStatsInfoApiMonitor.java:50-56）

proxyResponseConfiguration:
  responseSize: 16MB

modules:
  - io.trino.gateway.ha.module.QueryCountBasedRouterProvider
  - io.trino.gateway.uqp.UqpGatewayModule
```

### 1.3 在线网关配置（`uqp-gateway-serving`）

在线模式复用网关镜像，省略 `dataStore`、Flyway、外部 SQL 解析和 HR/表权限接口。授权使用 Console 快照，Adapter 查询归属由 `queryId` 和 Headless 实例的 `/livez` 确认。

```yaml
serverConfig:
  node.environment: prod_serving
  http-server.http.enabled: false
  http-server.https.enabled: true
  http-server.https.port: 8443
  http-server.https.keystore.path: /etc/uqp/tls/server.pem   # 来自 uqp-gateway-tls（含在线网关 Service SAN）
  http-server.https.keystore.key: ${ENV:UQP_TLS_KEY_PASSWORD}
  http-server.process-forwarded: false
  http-server.threads.max: 500
  http-server.max-request-header-size: 64kB
  proxy.http-client.max-connections-per-server: 256
  proxy.http-client.idle-timeout: 60s
  uqp.mode: serving
  uqp.serving.snapshot-source: console                # console（30s 拉只读快照 + 本地落盘兜底）或 file（纯 ConfigMap 离线模式）
  uqp.serving.snapshot-url: https://uqp-console.uqp.svc.cluster.local:8443/internal/v1/serving/snapshot   # 信任 /etc/uqp/ca/ca.crt（ConfigMap uqp-ca-bundle）
  uqp.serving.internal-token-file: /etc/uqp/internal-api/token   # Secret uqp-internal-tokens 的 serving 键，只能取快照
  uqp.serving.snapshot-cache-file: /var/cache/uqp/serving-snapshot.json   # 生产每 Pod 单独使用 emptyDir
  uqp.serving.query-id-hmac-key-file: /etc/uqp/serving-hmac/key           # 仅 JSON 接口的异步查询号用
  uqp.serving.http-api.enabled: false                 # 自定义同步/异步 JSON 接口（§2.7），默认关闭
  uqp.auth.service-token.key-dir: /etc/uqp/console-keys
  uqp.forward-sign.key-dir: /etc/uqp/sign
  uqp.forward-sign.active-kid: ${ENV:UQP_SIGN_ACTIVE_KID}
  uqp.kafka.bootstrap-servers: ${ENV:UQP_KAFKA_BROKERS}
  uqp.kafka.client-config-file: /etc/uqp/kafka-client.properties

# dataStore 省略 -> 跳过 Flyway 与全部 DB 初始化
routing:
  asyncTimeout: 130s
  forwardedHeadersEnabled: true

requestAnalyzerConfig:
  analyzeRequest: false

modules:
  - io.trino.gateway.ha.module.QueryCountBasedRouterProvider
  - io.trino.gateway.uqp.UqpGatewayModule
```

---

## 2 网关模块与双模式请求处理

分析入口依次定身份与租户、定数据源、解析 SQL 并判定表权限，再匹配资源组、选择目标与占位。在线入口直接使用授权快照。两个入口均剥离客户端伪造的转发身份，并以网关签名的短期 JWT 向后端传递已验证账号。

<a id="query-sequence"></a>

### 分析查询的提交、分页与异步计量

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

### 2.1 路径白名单与核心组件

路径规范化前置检查（`UqpPathGuardFilter`，`@PreMatching @Priority(900)`）：原始路径含 `..`、`//`、`%`、`;` 或未命中当前模式白名单的一律返回 `403 PATH_DENIED`。带 `X-Forwarded-*` 等转发头的请求在此之前已被 Airlift 回 `406`（`http-server.process-forwarded: false`）；`ProxyRequestHandler` 按真实连接给后端写 `X-Forwarded-Proto: https`。

| 模式 | 允许的路径 | 认证要求 | 处理方式 |
|---|---|---|---|
| 通用 | `GET /trino-gateway/livez`、`GET /uqp/readyz` | 无（`NetworkPolicy` 限制仅 kubelet/探针） | 探针 |
| 通用 | `GET /v1/info` | 无 | 返回本模式静态版本信息或转发 |
| 分析 | `POST /v1/statement` | token + 来源 + 表权限 + 并发/用量 | 经 `UqpProxyInterceptor` 治理后转发 |
| 分析 | `GET /v1/statement/...`、`DELETE /v1/statement/...` | 随机串（Trino 协议） | 零拷贝流式透传（4KB 流头窥探）或取消时释放占位 |
| 分析 | `POST /uqp/v1/token`、`GET /uqp/v1/catalogs` | token + 来源 | 预登记人 token / 返回开放 `cid` 目录 |
| 分析 | `GET/POST /gateway/backend/*`、`GET /uqp/v1/usage`、`POST /uqp/v1/usage/reset`、`POST /uqp/v1/slots/release` | token + 来源 + 仅 `svc_uqp_console` | 管理与用量运维接口（§2.8；后端删改均为 POST，见 `HaGatewayResource.java:59`） |
| 在线 | `POST /v1/statement` | `SERVING` JWT + 来源 + `cid` 白名单 + 只读检查 | 跳过表读权限、不调 SQL 解析服务，直转（§2.7） |
| 在线 | `GET /v1/statement/...`、`DELETE /v1/statement/...` | 随机串（Trino 协议） | 直转原后端 |
| 在线 | `POST /uqp/v1/query/sync`、`POST /uqp/v1/query/async`、`GET/DELETE /uqp/v1/query/async/{queryId}` | 仅 `uqp.serving.http-api.enabled=true` 时开放（默认关，回 `403 PATH_DENIED`）；`SERVING` JWT + 来源 + `cid` 白名单 + 只读检查，轮询与取消另验 `queryId` HMAC | 自定义同步/异步 JSON 接口（§2.7） |

模块内核心类（职责单一、内部保持清晰接口便于单测）：

| 组件 | 启用模式 | 职责 |
|---|---|---|
| `UqpForwardJwtSigner` | 两组 | 实现 `ProxyRequestAuthenticator`，用 `/etc/uqp/sign/<kid>.key` 为转发请求签发 5 分钟 RS256 转发 JWT（`sub` 为已验平台账号或翻页内部身份 `uqp-gateway`），并把 `X-Trino-User`、`X-Trino-Original-User` 统一写成该 `sub`、移除 `X-Trino-Original-Roles` |
| `UqpAuthService` | 两组 | 校验人 token（分析，对接 `TokenAuthenticator` SPI + `uqp_token_map` 12h 映射）或服务账号 JWT（本地 `console` 公钥验签）+ 来源网段 + 吊销 |
| `UqpAnalyticConfigStore` | 仅分析 | 每 30 秒从配置库加载配置快照，一次加载在一个只读事务里读完（`uqp_datasource`、`uqp_service_account`、`uqp_sa_token` 吊销、`uqp_person_revocation`、`uqp_tenant`、`uqp_tenant_member`、`uqp_resource_group`、`uqp_rg_rule`、`uqp_quota_override`、`uqp_query_ceiling`、`uqp_tenant_query_ceiling`、`uqp_spark_pool`、`uqp_adapter_group`、`uqp_adapter_cap`、`uqp_guard_rule`、`uqp_allowed_network`） |
| `UqpServingSnapshotStore` | 仅在线 | 每 30 秒从 `console` 拉取只读 JSON 快照（`ETag`）并原子刷盘至本地缓存文件；`console` 不可达时从本地缓存/种子 ConfigMap 加载，零配置库依赖 |
| `HeadlessAdapterDiscovery` | 两组 | 通过本入口已登记 Proxy 组的 Headless DNS 发现候选地址。`/readyz` 决定是否接新查询，`/livez` 暴露启动标识与组身份，用于定位已提交查询。排空进程可以继续提供已有页。 |
| `UqpProxyInterceptor` | 两组 | 实现 Fork 的 `ProxyRequestInterceptor`，编排分析/在线入口路由前治理、提交回调、4KB 流头窥探释放占位与取消回调 |
| `UqpServingQueryResource` | 仅在线 | JAX-RS 资源类，暴露 `/uqp/v1/query/sync` 与 `/uqp/v1/query/async/*` HTTP JSON 接口（默认关闭，§2.7） |

### 2.2 认证、来源检查与吊销

1. **提取凭据**：仅接受 `Authorization: Bearer <token>`；无头、非 Bearer 或 Basic Auth 一律回 `401 MISSING_TOKEN` 并带 `WWW-Authenticate: Bearer`。
2. **验签与身份识别**：
   - **服务账号 JWT**（三段式且 `iss=uqp-console`）：在本地 `/etc/uqp/console-keys/<kid>.pem` 校验 RS256 签名与 `exp`、`aud=uqp-gateway`；查本地快照确认账号 `status=ACTIVE` 且 `jti` 未吊销；分析模式要求 `workload ∈ {ETL, AGENT}`，在线模式要求 `workload == SERVING`，`console` 自己的 `svc_uqp_console`（`CONSOLE`）只能调管理接口（不符回 `403 WRONG_ENTRY`）。
   - **个人 token**（分析模式）：先查 Caffeine 缓存（上限 100,000，TTL 5 分钟），再按 token 的 SHA-256 查 PostgreSQL 的 `uqp_token_map`。首次验证调用企业 SSO 的 RFC 7662 Introspection（默认超时 3 秒），以数据库 UTC 时间写入 `first_verified_at`。有效期取平台 TTL（默认 12 小时）和 SSO 返回的到期时间中较早者。并发首次验证使用 `ON CONFLICT (token_hash) DO NOTHING`，随后读回同一条记录。若 `first_verified_at <= revoked_before`，返回 `401 REVOKED`。[个人 Token 验证](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java)
3. **来源 IP 检查**：因已关闭 `http-server.process-forwarded`，`getRemoteAddr()` 恒为真实 TCP 对端 IP。
   - 若 `getRemoteAddr()` 落在 `uqp.access.trusted-proxy-cidrs`（本集群跨集群 mTLS 中转 Pod 网段，§8.1）内，读取中转层写入的 `X-Real-IP`；其余同集群直连一律忽略请求自带的 `X-Real-IP`，直接取 `getRemoteAddr()`。
   - 验证等级为 `standard` 时校验客户端 IP 须命中当前入口允许网段（否则 `403 SOURCE_NOT_ALLOWED` 并附真实 IP）；`trusted` 跳过网段检查并立刻发一条 `TRUSTED_ACCESS` 审计记录。

共享网关从 `uqp_tenant_gateway` 读取已交付的专属入口，向该租户返回 `403 USE_DEDICATED_GATEWAY` 与 `endpointUrl`。独占网关由 Helm 配置 `uqp.owner-tenant`，对其他租户返回 `403 TENANT_GATEWAY_MISMATCH`。两个入口均执行此检查。

高频请求按 `kid` 复用 JWT 验签器和结果，同时检查过期时间、公钥轮换、吊销与入口网段。Proxy 缓存转发 JWT 的验签结果，CIDR 匹配复用解析后的掩码。

### 2.3 分析模式：定数据源（`cid` / catalog）与直接应答语句

数据源快照由 `UqpAnalyticConfigStore` 从配置库 `uqp_datasource` 加载（**只读元数据，绝不读 `uqp_datasource_secret` 密码表**）：
- **直接应答（不进后端、不占并发、不写审计）**：
  - `USE [catalog.]schema`：校验目标 catalog 已登记且 `status=ACTIVE`、对分析入口开放，直接回 Trino `FINISHED` 并带 `X-Trino-Set-Catalog` / `X-Trino-Set-Schema`；
  - `SHOW CATALOGS [LIKE ...]` 返回 `Catalog` 和 `Engine` 两列。Agent 可在选择目录前识别执行引擎（`TRINO`、`SPARK`、`MYSQL`、`DORIS`、`CLICKHOUSE`）。`LIKE` 按目录名过滤。
  - `GET /uqp/v1/catalogs`：返回 `[{"cid":"30","catalog":"c30","name":"...","engine":"SPARK","dialect":"spark"}, ...]`，供 `bd-cli` 与 AI Agent 发现方言。
- **定数据源**：
  - 取 `X-Trino-Catalog` 查所属 `cid`（未设则取 `uqp.default-trino-datasource`；未登记回 `CATALOG_NOT_FOUND`）；
  - 只查 Trino `system` 表的结构探测：若当前会话已在某 Trino 数据源则走该 Trino 数据源，否则走默认 Trino 数据源。

### 2.4 分析模式：SQL 解析与表权限判定

1. **会话属性安全校验**：解析全部 `X-Trino-Session`（URL 解码、不分大小写），禁止客户端设置 `query_max_run_time`、`query_max_execution_time`、`query_max_planning_time`、`resource_overcommit`、`retry_policy` 及任何 `uqp_*` 前缀（否则 `SESSION_PROPERTY_DENIED`）；允许客户端调低 CPU/扫描量/内存上限，提交时与资源组上限取较小者。
2. **只读降权头**：若请求带 `X-Uqp-Read-Only: true`（如 `bd-cli --read-only` / `--agent`），记录只读标记；后续凡识别出任何写目标表或写语句类型，一律回 `READ_ONLY_MODE`（只收紧不放宽）。
3. **按引擎解析与热缓存**：
   - **词法预检跳过冗余解析**：提交前先经注释感知词法预检（`TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs` / `couldBeSystemProbe`），仅当首语句可能是 `USE` / `SHOW CATALOGS` 或非 Trino 会话含 `system` 探测时才调用 Trino 解析器；普通 Spark / MySQL / Doris / ClickHouse 查询**完全跳过 Trino ANTLR4 解析**。
   - **Trino SQL**：网关内直接用 `trino-parser` `SqlParser` 解析，内置有界 Caffeine 缓存（key 为 `(sessionCatalog, sessionSchema, sqlHash)`，上限 100,000、TTL 15 分钟，受 `parseCacheMaxSqlChars` 限制，分析与在线双入口共享）；单次作用域遍历收集真实表与写目标（严格按 CTE 非递归/递归作用域消除 CTE 别名，按会话 `catalog`/`schema` 补全表名，补不全回 `PARSE_INCOMPLETE`；遇 `TableFunctionInvocation`、`SET PATH`、调用存储过程或 Iceberg `$` 元数据表回 `UNSUPPORTED_STATEMENT` / `METADATA_TABLE_DENIED`；引用其他数据源 catalog 回 `CROSS_DATASOURCE`）。
   - **Spark / MySQL / CK / Doris 分析 SQL**：复用提交入口已算好的 `sqlHash` 查本地有界解析缓存（key 为 `(dialect, defaultSchema, sqlHash)`，上限 100,000、TTL 15 分钟）；未命中则调 `uqp-sql-parser` `POST /v1/analyze`（超时 2s，单次 JSON 解析并识别 `retryable` 不缓存瞬时超时，失败回 `503 PARSER_UNAVAILABLE`），多语句、带 catalog 前缀、解析不完整或超长（> 512KB）一律拒绝。
4. **表权限判定（`AccessAuthorizer` SPI）**：
   - Trino `information_schema` 与扩展库标准表结构探测跳过表权限，系统进程/查询列表表直接回 `SYSTEM_TABLE_DENIED`；
   - 其余表将 `catalog` 替换为 `uqp_datasource` 登记的 `permissionName`，批量调 `AccessAuthorizer.authorize(identity, tableAccesses)`（本地 Caffeine 缓存，上限 200,000，TTL 60s；不可用回 `503 AUTHZ_UNAVAILABLE`；任一表无权回 `PERMISSION_DENIED / TABLE_DENIED` 并列明被拒表与读写）。

### 2.5 分析模式：资源组、选路与 Headless Adapter 发现

1. **定租户与资源组**：先定租户（§11.2），再只按本租户的分组规则定资源组（§3.1）。
2. **按数据源引擎选目标与组内调度策略**：
   - Trino：先取资源组的静态 `trino_group`（Trino 路由组，每个资源组都有，Trino 系统表探测也发往它），再经 `TrinoRoutingPolicyAdapter` 复用上游 `trino-gateway` 原生 `RoutingGroupSelector`（`FILE` MVEL 规则或 `EXTERNAL` 外部路由服务）；配置由配置库 `uqp_trino_routing_policy`（`mode` ∈ `{OFF, SHADOW, CANARY, ACTIVE}`、`canary_percent`、`external_url`、`timeout_ms`）热重载；调用前剥离客户端敏感头并注入验真上下文（`X-Uqp-Tenant`、`X-Uqp-Resource-Group`、`X-Uqp-Workload`、`X-Uqp-Vip-Tier`、`X-Uqp-Allowed-Routing-Groups`、`X-Uqp-Data-Source`），返回后强校验目标路由组必须位于租户允许清单、`X-Trino-Session` 仅允许收紧单查询上限、禁止注入 `uqp.*` 保留标签，超时或越界回退静态 Trino 路由组。OFF 沿用静态结果，SHADOW 异步记录策略与基线的差异，CANARY 对每次请求按配置百分比随机抽样，ACTIVE 对全部请求使用策略。配置库约每 10 秒刷新；静态模式已启用动态路由时，当前实现不会用数据库中的 OFF 覆盖它。[路由策略实现](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java)
   - Spark：取资源组的 `spark_pool`（Spark Engine）对应的 Spark Proxy（`uqp_adapter_group`）；分析入口直连 DB（MySQL / Doris / ClickHouse）：取数据源绑定的 `uqp_datasource.adapter_group_analytic`（分析入口 DB Proxy）。
   - **组内选后端**：Trino 路由组内启用上游 `QueryCountBasedRouterProvider`（按各 Trino Engine 运行/排队查询数动态选引擎）；Proxy 组按 `uqp_adapter_group.strategy` 选 Pod，只有 `ROUND_ROBIN`（默认）和 `RANDOM`，在 `console` 改，约 10–30 秒热生效、不重启；
   - **Headless Adapter 实例发现（零 `console` 编排）**：`HeadlessAdapterDiscovery` 每 5 秒对已登记 `uqp_adapter_group` 的 `headless_service` 执行 DNS 解析（Headless Service 设置 `publishNotReadyAddresses: true`）。`/readyz` 决定可接新查询的实例，`/livez` 标识仍能取页的进程。按组的 `strategy` 选出目标 `http://<Pod IP>:<port>`；无健康实例直接回 `503`。
3. **并发占位与用量检查**：查业务表时按 §3.3 占位，检查资源组按引擎并发与单账号并发、租户配额、Spark Engine 并发上限及 1 天/7 天用量。超限回 `429`（并发或配额满带 `Retry-After: 5`，用量超限写明恢复时刻）。启用过租户临时额外并发的租户和引擎无法确认占位时回 `503 TENANT_QUOTA_UNAVAILABLE`。其余租户启用生产副本确认时回 `503 QUOTA_UNAVAILABLE`，关闭确认时可降级放行。
4. **注入头与转发签名**：整行改写 `X-Trino-Client-Tags`（Trino 只读第一行）：剥离客户端自带的 `uqp.*` 标签，追加 `uqp.rg=<rg>,uqp.wl=<wl>,uqp.ds=<cid>`（租户 `vip_tier != NONE` 时附加 `uqp.vip=<P0|P1|P2>`，Spark 另附 `uqp.pool=<sparkPool>`）；写入单查询上限头与直连库保护规则会话设置，其中最长运行时长取 `min(资源组值, 租户覆盖 uqp_tenant_query_ceiling, 全局默认 uqp_query_ceiling)`；`UqpForwardJwtSigner` 签发转发 JWT。

`ResourceGroupMatcher` 按配置快照预建租户规则、时间窗、默认组与临时提额的索引。OFF 模式直接沿用静态路由，在线入口按授权快照复用单一 Trino 协调器的检查结果。

### 2.6 分析模式：翻页流式零拷贝透传与 4KB 流头窥探

- **提交响应**：内核解析初始 POST 响应一次，复用查询号。分析网关收到 HTTP 200 和查询号后，若已知终态就释放临时占位，否则将占位绑定到查询号，并发送提交审计。后端拒绝、缺少查询号或未能取得响应时，释放临时占位并记录拒绝。
- **翻页寻址**：
  - 分页 URI 经 `UqpForwardJwtSigner.extractPagingQueryId` 单遍无正则扫描校验并提取 `queryId`。
  - Adapter 的取页和取消回到创建查询的 Proxy 进程。寻址、宽限期及可重试状态统一见[查询归属](#proxy-page-ownership)。
  - Trino 查询：走本地缓存 → 配置库 `query_history` 主键查询（在线入口单协调器时直接复用快照缓存的唯一协调器 URL）；查不到由 Fork 显式回 `404`（绝不回退默认组），查库报错回 `503 QUERY_LOOKUP_FAILED`。
- **翻页流式零拷贝透传 + 4KB 流头窥探**：
  - `GET /v1/statement/...` 在 Fork 的 `ProxyRequestHandler` 中走 Servlet 3.1 `AsyncContext` 流式通道，**绝不分配 16MB `byte[]` 缓冲**：
    1. 读取后端 `InputStream` 的前 **4,096 字节**（`byte[4096]`），用 Jackson `JsonFactory` 流式扫描顶层字段名（Airlift `HttpClient` 已透明解压 gzip，流内恒为 UTF-8 JSON）：
       - 见到 `"nextUri"`（非空字符串）→ 判定为非终态（`hasNextUri = Optional.of(true)`），立即停止扫描；
       - 未见 `"nextUri"` 且已扫描到 `"columns"` / `"data"` / `"stats"` / `"error"` / `END_OBJECT` → 100% 确定终态（`hasNextUri = Optional.of(false)`），立即停止扫描；
       - 4KB 读满仍未出现上述任一字段 → 判定未知（`Optional.empty()`，保守保留占位，由 `uqp-usage-meter` 或 6 分钟 TTL 回收）。
    2. 回调 `onPaginationHeadPeek(queryId, hasNextUri, status)`：
       - HTTP 200 且确认终态时，释放已绑定的查询占位。HTTP 404/410 也可能只是取页令牌或路径不匹配，分析网关保留占位。
       - 若非终态 → 查网关本地 Caffeine 表 `lastRenewed`（TTL 55s），距上次续占位 ≥ 55s 才调 Redis `renew_slot(queryId)` 续占位、刷 6 分钟 TTL（绝不解析末尾 `stats`，绝不在翻页时扣用量！）。
    3. 立即将已读的 ≤ 4KB 缓冲 + 剩余 `InputStream` 以 **32KB 固定块**直接拷贝到 `HttpServletResponse.getOutputStream()` 后完成响应。
- **心跳与取消**：后端对查询心跳 HEAD 返回 200 时，分析网关按续租节流策略更新占位。只有整查询取消已获后端 2xx 确认时才释放占位。

#### 转发热路径的缓存

| 阶段 | 热路径机制 |
| --- | --- |
| **认证与网段** | 网关按 `kid` 预建 `JWTVerifier` 并缓存已验签服务账号 JWT（命中仍实时检查过期、公钥轮换、快照吊销与网段）；Proxy 组（`GatewayKeyStore`）同步缓存转发 JWT 验签结果；`CidrMatcher` 缓存不可变字节掩码。 |
| **请求体与响应** | `MultiReadHttpServletRequest` 直接复用已解码 SQL 字符串；`ProxyUtils` 未开启请求分析器时跳过重读与小写扫描；提交响应 JSON 单次解析并共享 `queryId`。 |
| **SQL 解析** | 非 Trino 查询经词法预检完全跳过 Trino ANTLR4；Trino（分析/在线双入口）与外置解析器均内置 100,000 条有界解析缓存并复用单次 `SHA-256`；在线入口词法守卫单遍折叠空白并在 `SELECT` 时跳过 `topLevelWords`。 |
| **路由与匹配** | `ResourceGroupMatcher` 按快照引用预索引租户规则（含预解析时间窗）、默认组与临时提额；动态 Trino 路由在 `OFF` 时零拷贝短路；在线入口按快照引用缓存单 Trino 协调器检查。 |
| **翻页与透传** | 分页路径经无正则单遍扫描校验并提取 `queryId`；虚拟线程 4 KiB 流头窥探 + 32 KiB 零缓冲透传，续租 55 秒去重。 |

### 2.7 在线模式：Trino 协议与无状态中转

`uqp-gateway-serving`（在线网关，承接在线入口）用本地授权快照完成服务账号检查。它省略分析配额、配置库、外部 SQL 解析、HR 和表权限调用。在线入口 Proxy 组（Adapter）的后续页和取消按 §5.2 查原进程。在线入口默认使用标准 Trino 协议。下面的自定义 JSON 接口默认关闭（`uqp.serving.http-api.enabled=false`）。

1. **安全与直连库保护校验（单请求耗时 < 0.5ms）**：
   - 本地 `console` 公钥验签 `SERVING` JWT + 来源网段校验 + 检查本地快照吊销列表；
   - **数据源与 `cid` 应用级白名单校验**：先确认请求的 `cid` 已登记且配了在线入口后端（否则拒绝，明细码 `INVALID_CID`），再检查 `snapshot.servingGrants[account]` 是否包含该 `cid`（未授权拒绝，明细码 `DATASOURCE_DENIED`）；
   - **毫秒级词法只读硬保护**：剥离前导空白、单行 `--` / 块注释 `/*...*/` 后检查首关键字须为 `SELECT`、`WITH`、`EXPLAIN` 或 `SHOW`，并扫描引号外不得存在多语句分号 `;`（允许末尾单个分号）或 `INTO OUTFILE` 等写入子句，不符直接拒绝（明细码 `READ_ONLY_MODE`）；再叠加 `uqp-db-adapter-serving` 的在线只读 DB 账号兜底（§5.5）；
   - **参数化支持（JSON 接口）**：支持 `params` 数组绑定（转发给 `db-adapter` 安全参数化执行，或直接作为 Trino `EXECUTE IMMEDIATE` 参数），防 SQL 注入；
   - 从本地快照取出该 `(cid, SERVING)` 的全局（`tenant='*'`）直连库保护规则（超时、最大行数、最大字节、单实例并发上限）附在转发请求头中；
   - 转发 Trino、Spark 时整行改写 `X-Trino-Client-Tags`：剥离客户端自带的 `uqp.*` 标签，注入 `uqp.wl=SERVING`。
2. **HTTP 同步 / 异步 JSON 契约（默认关闭）**：
   - **同步查询**：`POST /uqp/v1/query/sync`
     - 请求：`{"cid":"48","sql":"SELECT shop_id, gmv FROM daily_sales WHERE dt = ? LIMIT 100","params":["2026-11-30"],"timeoutSec":5}`
     - 行为：由 `HeadlessAdapterDiscovery` 选一台健康的 `uqp-db-adapter-serving` Pod，转发查询（带 `uqp_sync_wait_ms=200` 及直连库保护上限，超时取 `min(timeoutSec, 保护上限)`）；Adapter 在 0.2s 快返窗口内完成小结果即单次返回，若超过 0.2s 网关内部短轮询至终态（受同步超时保护），组装统一 JSON 一次返还，入站请求不占分析配额，Adapter 的归属按 §5.2 路由：
     - 响应：`{"queryId":"...","cid":"48","columns":[{"name":"shop_id","type":"bigint"},...],"rows":[[101,9820.5]],"rowCount":1,"elapsedMs":18}`
   - **异步提交**：`POST /uqp/v1/query/async`
     - 请求同同步接口（可支持 `cid` 指向 `uqp-db-adapter-serving`、Trino 或 `uqp-spark-adapter` 慢报表，异步超时默认 30～120s）；
     - 行为：向目标后端提交查询拿到原始 `nativeQueryId` 后，返回带后端寻址与防篡改签名的复合句柄：
       句柄将服务账号、`backendKey` 和 `nativeQueryId` 绑定到签名。Adapter 用 `adapter-qid`，Trino 用 `trino:<已登记的 Trino Engine 名>`。分页位置另由签名游标绑定到查询。
     - 响应：`{"queryId":"<publicQueryId>","state":"RUNNING"}`
   - **异步轮询 / 取结果**：`GET /uqp/v1/query/async/{queryId}?cursor=...`
     - 任一在线网关副本均可用当前服务账号验证句柄与 `cursor`，将请求送回原 Trino Engine 或经归属发现找到的原 Proxy（Adapter）实例。
     - 响应：`{"queryId":"...","state":"RUNNING|FINISHED|FAILED|CANCELED","columns":[...],"rows":[...],"nextCursor":"...","error":null,"elapsedMs":1250}`
   - **异步取消**：`DELETE /uqp/v1/query/async/{queryId}` → 验签解码后向原后端发 `DELETE` 取消。
3. **只读快照刷新与离线兜底**：
   - `uqp.serving.snapshot-source=console` 时每 30 秒通过认证的内部 HTTPS 接口拉取快照（支持 ETag / `304 Not Modified`）。生产将有效快照缓存在 `/var/cache/uqp/serving-snapshot.json`：默认每 Pod 使用 64 MiB `emptyDir`，亦可在 Helm values 开启 `servingSnapshotCache`（支持 `existingClaim` 或自动创建 PVC）使 Pod 重建也能跨 Console 停机恢复；本机示例提供 PVC 和种子 ConfigMap。
   - 亦可设 `uqp.serving.snapshot-source=file` 纯读取 K8s ConfigMap（禁用 `subPath` 整目录挂载，每 30 秒热加载）。

### 2.8 管理接口、就绪检查与 `uqp.*` 配置项

- **就绪检查 `GET /uqp/readyz`**：
  - 分析模式：配置库连通 + `UqpAnalyticConfigStore` 首次加载成功 + `console` 公钥目录非空；通过回 200，否则 503（不依赖 Redis、`uqp-sql-parser`、`console` 在线）。
  - 在线模式：`UqpServingSnapshotStore` 已加载有效快照（来自 `console`、本地缓存或种子 ConfigMap 任一即可）+ `console` 公钥目录非空；就绪探针直接读取本地状态，无需访问 PG 或 Redis。这项检查不能代替真实 Adapter 的归属路由验收。
- **分析模式平台与用量运维接口**：
  - `POST /uqp/v1/token`：预登记人 token（验统一登录并 upsert `uqp_token_map`，返回 `{account, validUntil}`）；
  - `GET /uqp/v1/usage?resourceGroup=...&account=...&sparkPool=...`：仅 `svc_uqp_console`，返回指定资源组（按引擎拆分）、账号及 Spark Engine 的实时并发、1 天/7 天已用量、限额、剩余可用量及当前活跃 `queryId` 列表；
  - `GET /uqp/v1/usage?tenant=<id>`：仅 `svc_uqp_console`，返回 `{"tenant","trinoConcurrency","sparkConcurrency"}`，即这个租户在 Trino、Spark 上的在跑数；
  - `POST /uqp/v1/usage/reset`：仅 `svc_uqp_console`，调 Redis `reset_usage` Lua 重置全组或单账号当天（`1d`）或近 7 天（`7d`）用量，返回实际清零数额，由 `console` 记入 `uqp_usage_reset_log`（含租户）；
  - `POST /uqp/v1/slots/release`：仅 `svc_uqp_console`，按 `queryId` 调 `release_slot` Lua 释放占位：只清计数，不停查询；`console` 只让平台管理员用它。
- **核心 `uqp.*` 配置键**（统一前缀，外部服务均配显式超时防线程拖死）：

| 键（= 默认值） | 适用模式 | 说明 |
|---|---|---|
| `uqp.mode`（`analytic` \| `serving`） | 两组 | 切换分析网关（`uqp-gateway`）或在线网关（`uqp-gateway-serving`） |
| `uqp.auth.sso.introspection-url`、`uqp.auth.sso.timeout=3s` | 仅分析 | 统一登录校验地址与超时 |
| `uqp.auth.person-token.ttl=12h`、`uqp.auth.cache-size=100000` | 仅分析 | 人 token 网关有效期与本地缓存上限 |
| `uqp.auth.service-token.key-dir=/etc/uqp/console-keys` | 两组 | `console` JWT 公钥目录 |
| `uqp.access.trusted-proxy-cidrs`、`uqp.access.client-ip-header=X-Real-IP` | 两组 | 可信跨集群 mTLS 中转 Pod 网段 |
| `uqp.identity.hr.url`、`uqp.identity.timeout=3s`、`uqp.identity.cache-size=100000` | 仅分析 | HR 系统地址、超时与缓存上限 |
| `uqp.authz.url`、`uqp.authz.timeout=3s`、`uqp.authz.cache-size=200000` | 仅分析 | 权限中心地址、超时与缓存上限 |
| `uqp.parser.url`、`uqp.parser.timeout=2s`、`uqp.parse-cache.max-sql-chars=32768` | 仅分析 | `uqp-sql-parser` 地址、超时与缓存最大 SQL 字符数 |
| `uqp.config.reload-interval`、`uqp.adapter.dns-reload-interval=5s` | 两组 | 生产 Helm 将分析网关的配置刷新设为 10 秒、在线网关的快照刷新设为 30 秒。两个入口通过 Headless DNS 发现 Proxy 实例。 |
| `uqp.redis.uri`、`uqp.redis.sentinel.*`、`uqp.redis.require-replica-ack`、`uqp.redis.timeout`（默认 200ms） | 仅主查询网关 | 用于并发占位与 1d/7d 用量。自建 Sentinel 同集群默认使用 `redis://`，跨集群使用 `rediss://` 并校验证书。支持固定可写 URI。 |
| `uqp.usage.day-offset=+08:00` | 仅分析 | 近期配额的自然日时区。 |
| `uqp.default-trino-datasource` | 仅分析 | 未设 catalog 时的默认 Trino `cid` |
| `uqp.trino.routing-selector.mode=OFF`、`uqp.trino.routing-selector.canary-percent=0` | 仅分析 | 原生 `RoutingGroupSelector` 初始运行模式与灰度比例。配置库热更新及 OFF 的覆盖条件见 §2.5 |
| `uqp.forward-sign.key-dir=/etc/uqp/sign`、`uqp.forward-sign.active-kid` | 两组 | 网关到后端转发 JWT 私钥目录与当前 `kid` |
| `uqp.kafka.bootstrap-servers`、`uqp.kafka.client-config-file` | 两组 | 审计 Kafka 连接与客户端参数 |

### 2.9 4 个对外企业 SPI 与内部模块契约

网关公开四个可替换的企业接口。分组规则、并发控制、来源网段匹配和 Proxy 实例发现由平台模块实现。[企业 SPI 声明](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)

| 接口 | 职责 |
| --- | --- |
| `TokenAuthenticator` | 验证个人 SSO token，返回是否有效、账号和到期时间。服务账号 JWT 由网关使用 Console 公钥验证。 |
| `AccessAuthorizer` | 按账号、账号类型与负载类型解析企业身份，再对查询涉及的数据表授权。默认接入 HR 与权限中心。 |
| `DataSourceCatalog` | 按数据源 ID 加载元数据。DB Proxy 的连接凭据由 Console 内部接口提供（§6.2）。 |
| `AuditPublisher` | 按主题和事件键发送结构化审计记录，默认发往 Kafka。 |

企业外部系统默认对接协议（`AccessAuthorizer` 与 `TokenAuthenticator` 默认实现）：
```text
统一登录  POST <uqp.auth.sso.introspection-url> (RFC 7662 表单 token=…)
          -> {"active":true,"sub":"alice","aud":"uqp-gateway","exp":1796123456}
HR 系统   GET <uqp.identity.hr.url>/employees/{account}
          -> {"employeeId":"E10086","deptPath":["D1","D12","D1205"]}
权限中心  GET <uqp.authz.url>/accounts/{account}/data-roles -> {"roles":["r_analyst","r_sales"]}
          POST <uqp.authz.url>/table-grants {"tables":[{"permissionName":"lake","schema":"s","table":"t"}]}
          -> {"grants":[{"permissionName":"lake","schema":"s","table":"t","read":["r_analyst"],"write":["r_etl"]}]}
```

---

## 3 并发占位与异步用量计量（Redis + `uqp-usage-meter`）

分析网关（含租户专属分析网关）和实时计量器使用 Redis。生产自建拓扑为 1 主、2 个副本和 3 个 Sentinel，零 PVC。同集群使用 `redis://`，跨集群使用 `rediss://`。客户端用 `uqp-discovery` 查主、用 `uqp-quota` 读写数据。生产启用 `noeviction` 和 `WAIT 1`，分析网关在需要占位的查询放行前、Meter 在提交相应 Kafka 位点前均要求副本确认。[Redis 部署、巡检与切主](redis-sentinel-production.md)

### 3.1 资源组匹配与限额模型
- 规则按 `priority` 升序匹配（数值越小优先级越高），单条规则可组合：`accounts`、`data_roles`、`depts`（前缀匹配 `deptPath`）、`workloads`、`data_sources`（`cid` 列表）、`time_windows`（东八区 `HH:mm-HH:mm`）。只匹配本租户资源组的规则，取第一条命中，全部未命中落入本租户 `is_default=1` 的默认资源组（定租户见 §11.2）。
- 限额维度（含 `V8__per_engine_rg_concurrency.sql` 按引擎拆分）：
  - **资源组按引擎独立并发与组内单账号并发**：`uqp_resource_group` 与 `uqp_quota_override` 新增 6 个可空字段：`trino_max_concurrency` / `trino_max_concurrency_per_account`、`spark_max_concurrency` / `spark_max_concurrency_per_account`、`db_max_concurrency` / `db_max_concurrency_per_account`（避免轻量 DB 查询、Trino 分析与重型 Spark 作业互相挤占；滚动升级期间字段为空时兼容回退到旧列 `max_concurrency` / `max_concurrency_per_account`）；
  - **租户配额**：Trino、Spark 各自独立的总并发上限（直连 DB 不占租户配额）；
  - **Spark Engine 并发上限**：`uqp_spark_pool.max_concurrency`；
  - **累计用量**：Trino 累计 CPU 时长（毫秒）与 Spark 累计占池时长（毫秒）的 **1 天 / 7 天** 组级与单账号上限（自然日按 `+08:00` 划分，7 天含当天；直连 DB 不计累计用量）。

### 3.2 Redis 键

键名中的 `{}` 是 Redis Cluster 的 Hash Tag：同一个 `{}` 里的键落在同一槽位，一段脚本只操作同一槽位的键。

| 键 | 类型 | 过期 | 说明 |
|---|---|---|---|
| `uqp:slot:p:{pendingId}` | Hash | 60s | 提交转发前的临时占位，字段 `rg`、`acct`、`rgEngine`（`trino` / `spark` / `db`，旧记录缺省为空）；Trino、Spark 查询另有 `tenant`、`engine`（`trino` 或 `spark`）、`tenantExtra`，Spark 另有 `pool` |
| `uqp:slot:q:{queryId}` | Hash | 360s | 已接下查询的占位，字段同上；每个查询最多每 55 秒续一次，终态或取消即删 |
| `uqp:done:{queryId}` | String | 60s | 已结束标记：完成事件早于绑定到达时写 |
| `uqp:conc:rg_z:{rg}:<engine>` | ZSET | 无 | 资源组按引擎在跑查询（`engine` 为 `trino` / `spark` / `db`，V8 起按引擎独立限流；滚动升级兼容清理无 `rgEngine` 旧槽位的 `uqp:conc:rg_z:{rg}`） |
| `uqp:conc:acct_z:{rg}:<engine>:<acct>` | ZSET | 无 | 组内该账号按引擎在跑查询（滚动升级兼容清理无 `rgEngine` 旧槽位的 `uqp:conc:acct_z:{rg}:<acct>`） |
| `uqp:conc:tenant_z:{tenant}:<engine>` | ZSET | 无 | 使用该租户共享名额的查询，`engine` 为 `trino` 或 `spark` |
| `uqp:conc:tenant_extra_acct_z:{tenant}:<engine>:<account>` | ZSET | 420s | 该账号占用的专属名额。新占位、绑定和续租会刷新键的 TTL |
| `uqp:conc:tenant_extra_z:{tenant}:<engine>` | ZSET | 420s | 租户在该引擎上的专属查询汇总，用于计入租户在跑总数 |
| `uqp:conc:pool_z:{pool}` | ZSET | 无 | Spark Engine 在跑查询 |
| `uqp:usage:rg:{rg}:<meter>:<yyyyMMdd>` | String | 9d | 资源组单日用量（毫秒），`meter` 为 `cpu` 或 `spark` |
| `uqp:usage:acct:{rg}:<meter>:<yyyyMMdd>` | Hash | 9d | 单日各账号用量（账号 → 毫秒） |
| `uqp:metered:{rg}:<queryId>` | String | 至完成日后第 9 天 | `uqp-usage-meter` 去重 |

并发只看 ZSET。每个在跑查询是一个成员（`pendingId` 或 `queryId`），分值是过期时刻（Unix 秒）。先 `ZREMRANGEBYSCORE -inf now` 清掉过期成员再 `ZCARD`，进程崩溃或超时不会让计数漂移。

<a id="quota-scripts"></a>

### 3.3 原子脚本

每段 Lua 只碰一个槽位。跨槽位的步骤按下面的顺序执行，后一步失败就撤回前一步：
1. **占位（提交前）**：只有业务表查询占位；`SHOW`、`DESCRIBE`、`USE`、`SET`、表结构探测和不读表的语句（如 `SELECT 1`）不占位，也不占配额。
   - `{rg}` 脚本清理过期成员，按当前引擎（`trino` / `spark` / `db`）检查资源组并发、账号并发以及 1 天/7 天组级与账号级用量（读 7 个日键），都通过就把 `pendingId` 加进当前引擎对应的两个 ZSET（`uqp:conc:rg_z:{rg}:<engine>` 与 `uqp:conc:acct_z:{rg}:<engine>:<acct>`）；
   - Trino、Spark 查询在 `{tenant}` 脚本中优先占共享名额，基础容量取 `uqp_tenant.trino_quota` 或 `spark_quota`。基础容量大于零且全租户共享临时额外并发有效时，共享上限为基础容量加临时增加数。到期立即恢复基础上限，既有查询继续按原租期执行。共享已满时，只有匹配租户、引擎、账号且尚未过期的专属授权可以使用额外名额。租户基础配额为 0 时拒绝。占位记录保存类别，Gateway 和 Meter 据此操作原有名额，授权到期后仍可续租或释放已有占位。
   - Spark 查询最后跑 `{pool}` 脚本，检查 Spark Engine 总并发并登记；
   - 都通过后写 `uqp:slot:p:{pendingId}`（含 `rgEngine`）。
   - 超限返回 `CONCURRENCY_GROUP`、`CONCURRENCY_ACCOUNT`、`TENANT_QUOTA_FULL`、`POOL_FULL`，或 `CPU_1D`、`CPU_7D`、`ACCOUNT_CPU_1D`、`ACCOUNT_CPU_7D`、`SPARK_1D`、`SPARK_7D`、`ACCOUNT_SPARK_1D`、`ACCOUNT_SPARK_7D`；网关回 `429`，原因用中文写明哪一项满了、当前数和上限，`TENANT_QUOTA_FULL` 还写明租户和引擎。
2. **绑定（`onQuerySubmitted`）**：
   - 先把各 ZSET 里的 `pendingId` 换成 `queryId`（分值 `now + 360`）；
   - 再在 `{queryId}` 脚本里检查已结束标记并写 `uqp:slot:q:{queryId}`；
   - 有已结束标记说明查询已结束，撤回各 ZSET 并返回 `ALREADY_DONE`。
3. **续占位（翻页非终态）**：每个查询最多每 55 秒一次，刷新占位记录的过期时间和各 ZSET 的分值，不碰用量。
4. **释放（终态、取消、转发失败、平台管理员手动释放）**：读占位记录，从记录指向的各 ZSET 删除成员并删记录，幂等。手动释放只清计数，不停查询。
5. **记用量（`uqp-usage-meter`）**：
   - 先取走占位记录；记录不在就写已结束标记，让随后的绑定当场释放；
   - 按记录释放它指向的 `{tenant}`、`{pool}` 集合，记录里的资源组或账号与事件不同时，也释放记录那一组的 `{rg}` 集合；
   - 再用一段 `{rg}` 脚本释放事件里资源组和账号的集合，并按 `queryId` 只记一次用量：去重键 `uqp:metered:{rg}:<queryId>` 不存在才写入，并按完成日 `INCRBY` 组级、`HINCRBY` 账号级用量；
   - 记录不在时按事件里的 `sparkPool` 释放池集合；租户集合里的成员这时已被网关释放，或随 6 分钟过期回收；
   - 完成日已出 7 天窗口的记录跳过。
6. **清零（`console`）**：按整组或单账号清当天或近 7 天的用量，返回清掉的毫秒数，`console` 记入 `uqp_usage_reset_log`。

### 3.4 `uqp-usage-meter` 轻量消费者设计

- **形态**：无状态 Java 服务（部署见 §8.2），消费者组 `uqp-usage-meter` 同时订阅 `uqp-audit-trino` 与 `uqp-audit-adapter`。
- **提取规则**：
  - Trino 事件：解析 `eventPayload.metadata.queryId`、`context.user`、`context.clientTags`（`uqp.rg=`、`uqp.wl=` 各取最后一个，网关的标签追加在客户端标签之后），用量取 `statistics.cpuTime`（转毫秒），`meter = "cpu"`；没有 `uqp.rg=` 或 `uqp.wl=SERVING` 的（在线入口、系统探测查询）跳过；
  - Adapter 事件：解析 `queryId`、`account`、`resourceGroup`、`sparkPool`、`engine`、`usage`、`usageMs`；`resourceGroup` 为空或 `usage=serving` 的跳过；`engine == SPARK` 时 `meter = "spark"`，其余 `db-adapter` 记录只兜底释放占位、不计用量。
- **可靠性**：逐条入账，入账后才提交该条的 Kafka 位点；解析不了的记录计 `parse_error` 后跳过；Redis 调用失败时退回本批没入账的记录，稍后重试（计 `uqp_usage_meter_redis_retries_total`）；Redis 回数据错误（如键类型不对）的那条计 `redis_error` 后丢弃；每步幂等，重投不重复记（指标见 §9.1）。
- **存活检查**：`/livez` 在消费循环已停或 120 秒没拉取时回 503；消费循环出错时进程退出，由 K8s 重启。

---

## 4 错误码、审计与 Kafka

### 4.1 统一错误码

- **分析模式（Trino 协议）**：认证/来源/管理鉴权回 HTTP `401` / `403`；限额回 `429`（资源组、账号、租户配额或 Spark Engine 满带 `Retry-After: 5`，用量超限不带；超限码见 §3.3）；依赖故障回 `503`；翻页查不到回 `404`；其余业务拒绝回 HTTP `200` 标准 Trino `QueryError`（`PERMISSION_DENIED`、`NOT_SUPPORTED`、`SYNTAX_ERROR`、`CATALOG_NOT_FOUND`、`EXCEEDED_TIME_LIMIT`、`EXCEEDED_RESULT_LIMIT`、`USER_CANCELED`、`ABANDONED_QUERY`、`GENERIC_USER_ERROR`、`GENERIC_INTERNAL_ERROR`），明细码含 `TABLE_DENIED`、`READ_ONLY_MODE`、`PARSE_INCOMPLETE`、`CATALOG_PREFIX`、`CROSS_DATASOURCE`、`MULTI_STATEMENT`、`SESSION_PROPERTY_DENIED`、`SYSTEM_TABLE_DENIED`、`METADATA_TABLE_DENIED`、`ADAPTER_FULL` 等。
- **在线模式**：走 Trino 协议时同分析模式；下面的 JSON 错误体只用于默认关闭的 JSON 接口（§2.7），统一返回 `{"code":"...","message":"...","queryId":"..."}`：
  - `401`（`MISSING_TOKEN` / `BAD_TOKEN` / `TOKEN_EXPIRED` / `REVOKED`）
  - `403`（`WRONG_ENTRY` / `SOURCE_NOT_ALLOWED` / `DATASOURCE_DENIED` / `PATH_DENIED`）
  - `400`（`READ_ONLY_MODE` / `INVALID_CID` / `INVALID_QUERY_ID` / `SQL_SYNTAX_ERROR`）
  - `404`（`QUERY_NOT_FOUND`）
  - `429`（`ADAPTER_FULL`，带 `Retry-After: 1`）
  - `504`（`QUERY_TIMEOUT`）/ `503`（`BACKEND_UNAVAILABLE`）/ `422`（`EXCEEDED_RESULT_LIMIT`）

### 4.2 提交记录与拒绝记录（`uqp-audit-gateway`）

每条记录为 UTF-8 JSON，key 为 `queryId`（无则空）：
- **公共字段**：`recordType`（`SUBMITTED` \| `REJECTED` \| `TRUSTED_ACCESS`）、`recordId`（UUID）、`recordTime`（UTC 毫秒）、`entry`（`analytic` \| `serving`）、`gatewayInstance`（Pod 名）、`queryId`、`account`、`accountType`（`PERSON` \| `SERVICE`）、`employeeId`、`deptPath`、`owner`、`tenant`、`workload`、`level`（`standard` \| `trusted`）、`clientIp`、`source`、`method`、`path`。
- **`SUBMITTED` 附加字段**：`cid`（数据源编号）、`engine`、`catalog`、`schema`、`statementType`、`tables`（`[{name:"<perm>.<schema>.<table>", access:"READ|WRITE", grantedBy:[...]}]`，在线模式为空）、`resourceGroup`、`ruleId`、`forwardGroup`、`sparkPool`、`backend`、`limits`、`sql`、`sqlHash`（SHA-256）、`preparedSql`。
- **`REJECTED` 附加字段**：`stage`（`AUTH` \| `SOURCE` \| `PARSE` \| `PERMISSION` \| `LIMIT` \| `FORWARD`）、`reason`、`httpStatus`、`errorName`、`usage`（限额拒绝时带 `{dimension, current, limit}`，`dimension` 即 §3.3 的超限码，如 `TENANT_QUOTA_FULL`）、已知的 `cid`/`catalog`/`resourceGroup`/`sql`。

### 4.3 完成记录（`uqp-audit-adapter` 与 `uqp-audit-trino`）

Adapter 查询到终态（完成、失败、取消、闲置回收、排空到期）时只发一条，发往 `uqp-audit-adapter`（key 为 `queryId`）：`recordType=COMPLETED`、`recordId`、`recordTime`、`queryId`、`adapterGroup`、`adapterInstance`、`usage`（`analytic` \| `serving`）、`account`、`resourceGroup`（只取网关打的 `uqp.rg` 标签，没有就为空）、`sparkPool`、`workload`、`cid`、`engine`、`catalog`、`schema`、`sql`、`state`（`FINISHED` \| `FAILED`）、`errorName`、`errorMessage`（≤ 2KB）、`createTime`、`endTime`、`elapsedMs`、`queuedMs`、`usageMs`（Spark 为 `endTime - createTime`，失败和取消也算；db-adapter 为空）、`rows`、`bytes`。

Trino 启用自带 Kafka 审计插件（仅开启完成事件、关闭创建事件并裁剪执行计划），发往 `uqp-audit-trino`，与 Adapter 按 `queryId` 映射统一列入数据平台审计湖表。

### 4.4 Kafka 主题与生产者参数

| 主题 | 生产者 | 消费者 |
|---|---|---|
| `uqp-audit-gateway` | 分析网关（`uqp-gateway`）、在线网关（`uqp-gateway-serving`） | 数据平台（落审计湖表） |
| `uqp-audit-adapter` | `spark-adapter`、`db-adapter` | 数据平台 + `uqp-usage-meter` |
| `uqp-audit-trino` | Trino Engine | 数据平台 + `uqp-usage-meter` |

生产者直接使用 Kafka 客户端自带的异步缓冲与发送线程（发送失败或缓冲超时则丢弃并计 `uqp_audit_dropped_total{source}`），统一参数：`acks=all`、`enable.idempotence=true`、`linger.ms=50`、`batch.size=65536`、`compression.type=zstd`、`max.request.size=5242880`（可经客户端配置文件按需调整 `buffer.memory`、`max.block.ms`）。生产使用公共 Kafka 管理方提供的三个审计主题、读写权限和保留窗口。接入时确认主题允许的最大消息大小可承接生产者配置。本机开发清单关闭自动建主题，由初始化任务创建每主题 3 个分区、`max.message.bytes=5242880`、保留 7 天的示例主题。

---

## 5 Proxy 组（Spark Proxy `spark-adapter` 与 DB Proxy `db-adapter`）

Adapter 对网关实现 Trino 协议，通过 `QueryEngineDriver` 接入具体引擎。连接、会话、待取行和重试页属于创建查询的进程，网关按[查询号与进程归属](#proxy-page-ownership)发送后续取页和取消。

### 5.1 通用外壳与 `QueryEngineDriver`

驱动声明自身类型，接收查询请求与连接配置，把列、行、终态及可用的原生指标交给结果接收器。通用外壳按查询号取消引擎工作并回收资源。[驱动声明与流式回调](../uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/QueryEngineDriver.java)

- 通用外壳基于 Javalin（Jetty）提供 HTTP 服务，统一负责：转发 JWT 验签、HTTP `/v1/statement` 提交/翻页/心跳/取消、单页 ≤ 1MB 编码、小结果快返窗口（0.2s）、护库行数/字节/时长强停、每实例并发信号量、优雅排空与 `uqp-audit-adapter` 完成审计。
- 新增引擎类型只需实现 `QueryEngineDriver`，零改动通用协议与治理代码。

<a id="52-trino-协议查询号编码与-k8s-statefulset-寻址"></a>

<a id="proxy-page-ownership"></a>

### 5.2 Trino 协议、查询号与 Adapter 归属

- 新 ID 为 `yyyyMMdd_HHmmss_nnnnn_uqpa<boot32hex><nonce32hex>z<groupSlug>z`。两段 32 位十六进制数分别标识进程本次启动和单次查询。`groupSlug` 须匹配已为当前入口登记的组。客户端原样使用响应中的 `nextUri` 及其随机令牌。
- Adapter 签发查询号时直接将当前进程启动标识 `bootId`（128 位随机 hex）与 `groupSlug` 编入 `queryId`，不依赖 Redis。分析网关与在线网关凭 `queryId` 内的 `bootId` 与 `groupSlug`，从当前入口已登记 Proxy 组的 Headless DNS 和实例 `/livez` 确认 `bootId`、组、用途与引擎类型，无需任何外部状态存储。`/readyz` 用于选接新查询的进程，排空中的实例仍可供原查询取页。每次取页仍由对应 Adapter 校验随机令牌，取消也发往原进程。
- 如果实例目录暂时不可用，或该 `bootId` 从未被本网关观测到且仍处于 8 秒 DNS 传播宽限期内（覆盖 JVM 3 秒 DNS 缓存与 CoreDNS 同步窗口，避免 `maxSurge` 新 Pod 误判），返回 `503 ADAPTER_OWNER_UNAVAILABLE`，客户端可重试相同取页请求。超过宽限期或已观测过的 `bootId` 在完整扫描后确认消失，返回 `410 ADAPTER_OWNER_GONE`。同一进程上的会话已过期或取页令牌有误可返回 `404 QUERY_NOT_FOUND`。JDBC 连接和结果集、Spark Connect 结果迭代器、已缓冲的行及末页都不能跨 Adapter 进程恢复。平台不自动重跑 SQL，调用方决定何时安全地重新提交。
- **历史 ID 和迁移。** 旧版 StatefulSet 使用 `yyyyMMdd_HHmmss_nnnnn_<groupSlug>x<ordinal>`；新版 Adapter 一律签发上述 `uqpa<boot32hex><nonce32hex>z<groupSlug>z` 格式，不再需要 `UQP_REDIS_URI`。新版网关仍兼容按登记的组和 StatefulSet 序号取旧查询页。切换控制器前先暂停新提交并排空旧执行进程，新版分析/在线网关及三个 Proxy 组（Adapter）就绪后再开流量。回退至旧版前，同样先排空新版 Adapter 查询。[迁移与回退](../uqp-platform/deploy/k8s-production/README.md#adapter-迁移)
- 响应体直接复用 Trino 官方客户端数据结构（`QueryResults`、`Column`、`StatementStats`、`QueryError`），并保证顶层字段按 `id → infoUri → partialCancelUri → nextUri → columns → data → stats` 输出，确保网关 4KB 流头窥探 100% 命中。

### 5.3 转发 JWT 验签、护库限制、小结果直返与排空

- **转发 JWT 验签**：读取 `/etc/uqp/gateway-keys/<kid>.pem`（热重读目录约 1 分钟）验签 RS256 转发 JWT（5 分钟有效），拒绝未带或伪造转发签名的直连请求（401）。
- **并发与护库限制**：从网关带来的 `X-Trino-Session` 读取 `uqp_max_concurrency_per_instance`、`query_max_run_time`、`uqp_max_result_rows`、`uqp_max_result_bytes`、`uqp_sync_wait_ms`；
  - 请求没带的上限取默认值：`db-adapter` 运行时长 60 秒、50,000 行、50MiB；`spark-adapter` 运行时长 3 小时，不设行数和字节上限（Spark 只限运行时长）；
  - 并发满等待上限：分析入口 Proxy 组 ≤ 5 秒、在线入口 DB Proxy ≤ 0.1 秒，仍满立即回 `429 ADAPTER_FULL`（带 `Retry-After`）；
  - 结果行数或编码字节超直连库保护上限：立刻 `cancel()` 底层执行并回 `EXCEEDED_RESULT_LIMIT`（提示加 `LIMIT`，不静默截断）；
  - 5 分钟无翻页且无心跳自动取消并标 `ABANDONED_QUERY`。
- **小结果一次直返**：提交后等待 `min(uqp_sync_wait_ms, 200ms)`，若查询已完成且结果 ≤ 1MB，在初始 `POST` 响应里直接带回全部列与行（无 `nextUri`），在线入口快查只需 1 次后端 RTT。
- **优雅排空（Deployment 与 Headless Service）**：
  - 所有 Adapter Deployment 采用 `maxSurge: 1, maxUnavailable: 0`（先起新 Pod 就绪，再缩旧 Pod，滚动期间短暂预留 `N+1` 副本连接余量）；
  - 两阶段排空：`GET /readyz` 正常回 200；收到 `SIGTERM` 立即置 `unready=true` 使 `/readyz` 回 `503`，但在 `UQP_PRE_DRAIN_GRACE_SEC`（默认 10s）宽限期内仍继续接纳尚未刷新路由的 Gateway 发来的 `POST /v1/statement`，等各 Gateway 5s/10s 健康探测全部摘除该 Pod 后再置 `draining=true` 停止接新查询；
  - 因 Headless Service 设 `publishNotReadyAddresses: true`，Pod DNS 在排空期间持续可达，在跑查询正常翻页直至完成；
  - 最长等待 `drain_timeout_sec`（`spark-adapter` 默认 1800s、`db-adapter` 默认 120s），到期取消残余查询（`INSTANCE_STOPPING`）并退出。

### 5.4 Spark 驱动（SCS）

- 内网经 Spark Connect（gRPC）直连本 Spark Engine 常驻 SCS，Spark 平台颁发的共享 token 以 `Authorization: Bearer` 发送（挂载 `/etc/uqp/scs-token/token`，每个查询重读，支持轮换）。Spark 池维护人负责已有服务端的配置。接入时与其确认 Spark 4.0 及以上的 `spark.connect.authenticate.token`、3 小时以上的会话超时（`spark.connect.session.manager.defaultSessionTimeout` 默认 60 分钟），以及 SCS 自带的无认证 Web UI 已关闭。
- 每个查询一个 Spark Connect 会话，查询结束即释放（`ReleaseSession`），会话状态不会带到下一个查询；默认库取 `X-Trino-Schema`，用 catalog 关系 `SetCurrentDatabase` 设置；取消时先按操作 ID 发 `Interrupt`，再取消调用，最后释放会话。
- 不支持 `SET`、`USE`、事务、临时表、`ADD`、`CACHE` 等会话语句（回 `SESSION_STATEMENT`）；支持绑定字面量参数。
- 结果按 Arrow 批次到达；数组、map、struct、interval 以 varchar 返回（嵌套值为 JSON 文本）。Spark 结果不设行数和字节上限：客户端读得慢时 gRPC 流控只挡住网络这一段，SCS 仍会算完整个结果，没发出的 Arrow 批次留在 SCS driver 内存里。
- 每页 `elapsedTimeMillis` 从提交算起至终态停止，终态写入 `uqp-audit-adapter` 的 `usageMs` 供 `uqp-usage-meter` 异步累计。

### 5.5 DB 驱动（MySQL / CK / Doris）

- **按 `(cid, usage)` 动态拉取凭据与缓存（不让调用方感知密码）**：
  - 收到针对某 `cid` 的查询时，根据自身环境变量 `UQP_ADAPTER_USAGE`（`analytic` 或 `serving`）查询本地连接池缓存；
  - 未命中时，以及后台每 60 秒，调 `console` 内部只读接口 `GET /internal/v1/datasources/{cid}/connection?usage=<analytic|serving>`（HTTPS 8443，信任 `uqp-ca-bundle` 里的内部 CA；带 `adapter` 内部令牌，§6.2），拿到连接凭据 `{jdbcUrl, username, password}` 及 `cid`、`usage`、`engine`、`version`；带上次的 `ETag`（`If-None-Match`）时凭据没变回 `304`。`version` 变了，或地址、账号、密码变了，就为该 `cid` 新建 HikariCP 连接池平滑替换旧池；
  - **高可用兜底**：已建立的连接池驻留内存，凭据接口短时不可用或 `console` 停机时继续服务全部已缓存 `cid`，零中断。
- **驱动与连接清理**：MySQL、Doris 用 MySQL Connector/J，ClickHouse 用官方 JDBC 驱动（HTTP）；一条语句不是纯读、执行失败或中途被停时，它用过的连接先回滚再丢弃，事务和会话状态不会带给下一个查询。
- **在线入口 DB Proxy 强只读与连接收敛**：
  - `UQP_ADAPTER_USAGE=serving` 时：用 `console` 为该 `cid` 配置的 `serving` 只读数据库账号，并对连接调 `connection.setReadOnly(true)`。ClickHouse 驱动只把它当提示、Doris 可能忽略，只读靠账号：ClickHouse 用 `readonly=2` 的 profile（或 `readonly=0` 加只读授权），不能用 `readonly=1`，它会拒绝驱动随查询带的结果上限设置；
  - DB Proxy（`uqp-db-adapter`）实例数由对应的 Deployment 管理。按 `replicas × 每实例连接上限` 规划单库预算，扩容前确认后端容量。

---

## 6 Console（数据源管理 + 配置与 Token 后台）

`uqp-console` 彻底瘦身为**纯数据源管理 + 治理配置 + 服务账号/Token 后台**，**绝不调容器平台、绝不编排或对账 Adapter 副本**（编排 100% 归还 K8s）。

### 6.1 模块边界与高内聚分层

`uqp-console` 后端基于 Javalin（HTTPS 8443）提供接口，控制台前端位于 `uqp-console/web/`（基于 React 19 + TypeScript + Vite 7，编译产物输出至 `src/main/resources/ui/`），会话 cookie 采用标准 JWT（由当前主密钥派生签名密钥），写入参数由 Hibernate Validator 校验，配置库表结构由 Flyway 管理（历史表 `uqp_schema_history`，与 `trino-gateway` 的 `flyway_schema_history` 分开；开启 `UQP_SEED_DEMO=true` 时同步执行可重复演示种子脚本）。业务按 4 个低耦合域拆分，共享配置库持久化与审计日志：
1. **数据源域（`datasource`）**：统一管理全部 `cid` 数据源目录、catalog/权限名、Proxy 组映射、AES-256-GCM 加密凭据、连通性探活、老统一查询库 `cid` 批量迁移导入；对外提供 `db-adapter` 只读凭据接口与在线网关（`uqp-gateway-serving`）只读快照接口；
2. **账号与凭据域（`identity`）**：服务账号登记（挂靠责任主体与部门）、RS256 JWT 签发/多发/单吊销、按人吊销（对接离职流程）、在线服务账号（`SERVING`）在线服务数据源授权（`cid` 白名单）管理；
3. **分析治理域（`governance`）**：租户（§11）、资源组与分组规则（含预览试算）、按引擎并发/用量限额、查询安全红线（全局与租户级单查询最长运行上限、直连库保护规则）、入口允许网段、Trino 路由组与 Trino Engine 保护上限管理（底层同步 Trino 原生资源组，§8.3）、用量查看与清零、审批与交付跟踪、变更记录与回滚（§6.4）；
4. **维护任务域（`maintenance`）**：借 PostgreSQL 咨询锁（`pg_try_advisory_lock`）由一个副本每 5 分钟按 `ctid` 分批（每批 2000 行）清理：`uqp_token_map` 里过期满 1 小时的行，`query_history` 里 7h50m 前的行（赶在各网关自带的 8 小时清理之前，免得多台网关同时大批删除锁库）。

### 6.2 数据源管理（`cid` 目录、加密凭据与老系统迁移）

- **按 `cid` 屏蔽底层连接**：以 `cid`（数据源编号）为核心主键，支持批量导入既有数据源配置表，调用方（`bd-cli --cid 48`、在线入口查询）全程只需提供 `cid`，不感知底层地址与账号密码。
- **元数据与凭据分离（最小权限）**：
  - `uqp_datasource`：仅存非敏感目录与路由信息，分析网关每 30 秒只读此表；
  - `uqp_datasource_secret`：整份连接凭据（`jdbcUrl`、账号、密码）的 JSON 用 AES-256-GCM 加密后存 `ciphertext`，附 `key_version`（主密钥版本）与 `secret_version`（每改一次加 1）；主密钥来自 K8s Secret 挂载目录 `/etc/uqp/master-key/`（`v<N>.key`，`active-version` 指当前版本）或对接企业 KMS；**分析网关与在线网关绝不访问此表**。同一 `cid` 按 `usage`（`analytic` / `serving`）分别配分析账号与在线只读账号；没配 `serving` 凭据的 `cid` 在线入口查不了，不回退到分析账号。
- **两个内部只读接口**（HTTPS 8443，证书 Secret `uqp-console-tls`）：每个调用方一个静态内部令牌，放在 Secret `uqp-internal-tokens`，`serving` 给在线网关（`uqp-gateway-serving`）、`adapter` 给 DB Proxy（`uqp-db-adapter`），各自只能调自己的接口，打不开管理接口；`console` 每 10 秒重读令牌文件，换令牌不用重启。
  1. **给 `uqp-gateway-serving`**：`GET /internal/v1/serving/snapshot`（支持 `ETag / If-None-Match`，仅返回非敏感数据）：
     ```json
     {
       "version": "v20261201-018",
       "allowedNetworks": ["10.20.0.0/16"],
       "revokedJtis": ["..."],
       "adapterGroups": {"db-serving-gz": {"headlessService": "uqp-db-adapter-serving-gz.uqp.svc.cluster.local", "port": 8080, "statefulSet": "uqp-db-adapter-serving-gz"}},
       "trinoBackends": {"trino-bi-1": "http://trino-bi-1.trino.svc.cluster.local:8080"},
       "datasources": {"48": {"engine": "MYSQL", "adapterGroup": "db-serving-gz", "trinoCluster": null}},
       "servingGrants": {"svc_web_portal": ["48", "12", "20"]},
       "guardRules": {"48": {"maxRunTimeSec": 5, "maxRows": 10000, "maxBytes": 16777216, "maxConcurrencyPerInstance": 20}}
     }
     ```
  2. **给 `db-adapter`**：`GET /internal/v1/datasources/{cid}/connection?usage=analytic|serving`（认 `adapter` 共享令牌或 `adapter-<poolName>` 池级独立令牌；`db-adapter` 请求同时携带 `X-Uqp-Adapter-Pool: <adapterGroup>`）：当目标池配置了 `uqp_adapter_group.owner_tenant` 且 `uqp_datasource_tenant_grant` 存在该 `cid` 的租户授权记录时，仅当 `owner_tenant` 在授权列表内才放行，否则返回 `403 POOL_DATASOURCE_DENIED`；通过校验后返回解密后的连接凭据 `{jdbcUrl, username, password}` 加 `cid`、`usage`、`engine`、`version`（即 `secret_version`），带 `ETag`，`If-None-Match` 命中回 `304`（不解密），`Cache-Control: no-store`；数据源停用或没有该 `usage` 的凭据回 `404`。

### 6.3 服务账号、Token 签发/吊销与在线入口 `cid` 白名单

- 服务账号命名 `svc_[a-z0-9_]{3,40}`，`workload ∈ {ETL, AGENT, SERVING}`（`console` 自己的 `svc_uqp_console` 为 `CONSOLE`，只调网关管理接口），登记时选定所属租户（§11）；受信（`trusted`）token 最长 7 天，也是它的默认有效期；JWT 采用 RS256（头带 `kid`，claims 为 `iss=uqp-console`、`aud=uqp-gateway`、`sub`、`jti`、`iat`、`exp`），签发后 `uqp_sa_token` 仅存元数据不存明文 token；
- 在线服务账号（`SERVING`）的在线服务数据源授权（`cid` 白名单）存 `uqp_serving_grant`，只由平台管理员配，保存后 30 秒随快照自动生效于 `uqp-gateway-serving`。

### 6.4 Proxy 组、限额与回滚

- **Proxy 组与调度策略配置**：`uqp_adapter_group` 只登记 `name`、`kind`（`spark` \| `db`）、`entry`（`analytic` \| `serving`）、`spark_pool`、`headless_service`、`stateful_set`、`port`、`group_slug`（用于 `queryId` 编码与防 SSRF 白名单）及组内分配方式 `strategy`（`ROUND_ROBIN` \| `RANDOM`），支持在控制台「资源池管理 → Spark Engine / DB Proxy」直接登记（`POST /api/v1/adapter-groups`）、修改策略/独占归属（`PUT /api/v1/adapter-groups`）与删除未引用记录（`DELETE /api/v1/adapter-groups/{name}`）；Trino 路由组不配策略和权重，组内由 `trino-gateway` 自带策略选 Trino Engine。**不记录副本数、不记录实例 IP、不调用 K8s API**。
- **保存校验、变更记录与回滚**：
  - 保存前校验：直连库保护规则的全局兜底 `(tenant='*', data_source='*', workload='*')` 行必存在；租户相关的校验见 §11.1；
  - 每次保存在同一事务里往变更记录 `uqp_console_audit` 写一行：操作人、对象、改前和改后的值；
  - 回滚按对象做：在变更记录里选一条，把这个对象改前的值按普通保存写回，照常跑全部保存校验；能编辑这个对象的人就能恢复它，租户管理员能看到本租户的变更记录（§11.3）。
- **临时提额与临时额外并发**：资源组和组内账号可使用临时提额（`uqp_quota_override`）。平台管理员亦可为租户的 Trino 或 Spark 签发临时额外并发（账号留空时全租户共享；填写时只供该账号使用），两种授权均有截止时间并可提前撤销。[租户临时并发的授权和发布](../uqp-platform/deploy/k8s-production/README.md#给租户或指定账号临时增加并发)
- **查询安全红线（单查询最长运行上限与直连库保护规则）**：`uqp_query_ceiling`（全局单行，含 Trino/Spark 最长运行默认值，Spark 默认 3 小时）、`uqp_tenant_query_ceiling`（V7 新增，按租户覆盖单查询最长运行上限）与 `uqp_guard_rule`（V7 新增 `tenant` 列，支持全局 `*` 与租户级直连库保护规则），均由平台管理员在「查询安全红线」页面维护；Spark Engine 总并发上限在「资源池管理 → Spark Engine」维护；网关生效规则见 §2.5。
- **用量运维**：用量查询（`GET /uqp/v1/usage`）、用量清零（`POST /uqp/v1/usage/reset`）和强制释放并发（`POST /uqp/v1/slots/release`，只有平台管理员）都经 `console` 操作并留痕；预留 `console.approval.url` / `console.notify.url` 对接企业审批流与告警消息。

### 6.5 配置库核心 DDL（仅分析侧与 `console` 使用）

```sql
-- 1. 数据源目录（非敏感，分析网关只读此表）
CREATE TABLE uqp_datasource (
  cid                    VARCHAR(32)  PRIMARY KEY,
  name                   VARCHAR(128) NOT NULL,
  engine                 VARCHAR(16)  NOT NULL,  -- TRINO / SPARK / MYSQL / CLICKHOUSE / DORIS
  catalogs_json          JSON         NOT NULL,  -- [{"name":"c48","permissionName":"c48"}]
  adapter_group_analytic VARCHAR(64),
  adapter_group_serving  VARCHAR(64),
  trino_cluster_serving  VARCHAR(64),            -- 在线入口查 Trino 时用的 Trino Engine 名
  status                 VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
  updated_at             TIMESTAMP(3) NOT NULL
);

-- 2. 数据源连接与加密凭据（仅 console 读写，经内部接口给 db-adapter，网关不可访问）
CREATE TABLE uqp_datasource_secret (
  cid             VARCHAR(32)  NOT NULL,
  usage_type      VARCHAR(16)  NOT NULL,         -- analytic / serving
  key_version     INT          NOT NULL,         -- 加密用的主密钥版本
  secret_version  INT          NOT NULL DEFAULT 1, -- 凭据每改一次加 1，即内部接口返回的 version
  ciphertext      LONGBLOB     NOT NULL,         -- AES-256-GCM(iv || 密文 || tag)，明文为 {jdbcUrl, username, password} JSON
  updated_at      TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (cid, usage_type)
);

-- 3. 在线服务账号数据源授权白名单（谁授的看变更记录 uqp_console_audit）
CREATE TABLE uqp_serving_grant (
  account     VARCHAR(64) NOT NULL,
  cid         VARCHAR(32) NOT NULL,
  created_at  TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (account, cid)
);

-- 4. Proxy 组映射（无副本数与实例清单，编排归还 K8s）
CREATE TABLE uqp_adapter_group (
  name             VARCHAR(64)  PRIMARY KEY,
  group_slug       VARCHAR(32)  NOT NULL UNIQUE, -- 仅 [a-z0-9]，编入 queryId 防 SSRF
  kind             VARCHAR(16)  NOT NULL,        -- spark / db
  entry            VARCHAR(16)  NOT NULL,        -- analytic / serving
  spark_pool       VARCHAR(64)  UNIQUE,
  stateful_set     VARCHAR(128) NOT NULL,
  headless_service VARCHAR(256) NOT NULL,
  port             INT          NOT NULL DEFAULT 8080,
  strategy         VARCHAR(32)  NOT NULL DEFAULT 'ROUND_ROBIN', -- ROUND_ROBIN / RANDOM
  owner_tenant     VARCHAR(32)  NULL             -- 独占池归属租户（NULL 表示共享池）
);

-- 5. V5 / V6 治理增强表：数据源租户授权、Trino 路由策略、审批与交付跟踪（V6__approval_delivery_tracking.sql）
CREATE TABLE uqp_datasource_tenant_grant (
  cid        VARCHAR(64)  NOT NULL,
  tenant     VARCHAR(32)  NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  PRIMARY KEY (cid, tenant)
);

CREATE TABLE uqp_trino_routing_policy (
  id             SMALLINT     PRIMARY KEY CHECK (id = 1),
  mode           VARCHAR(16)  NOT NULL DEFAULT 'OFF' CHECK (mode IN ('OFF', 'SHADOW', 'CANARY', 'ACTIVE')),
  canary_percent INT          NOT NULL DEFAULT 0 CHECK (canary_percent BETWEEN 0 AND 100),
  external_url   VARCHAR(512) NOT NULL DEFAULT '',
  timeout_ms     INT          NOT NULL DEFAULT 150 CHECK (timeout_ms BETWEEN 10 AND 10000),
  updated_by     VARCHAR(128) NOT NULL DEFAULT 'uqp-console',
  updated_at     TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);

CREATE TABLE uqp_approval_request (
  id           BIGINT       GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  tenant       VARCHAR(32)  NOT NULL,
  kind         VARCHAR(32)  NOT NULL CHECK (kind IN ('TENANT_QUOTA', 'TENANT_EXTRA_CONCURRENCY', 'RESOURCE_ISOLATION', 'RESOURCE_SCALE')),
  requester    VARCHAR(128) NOT NULL,
  payload_json TEXT         NOT NULL,
  reason       VARCHAR(255) NOT NULL,
  status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERY_PENDING', 'APPROVED', 'REJECTED', 'CANCELED')),
  reviewer     VARCHAR(128) NULL,
  review_note  VARCHAR(255) NULL,
  created_at   TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  reviewed_at  TIMESTAMP(3) NULL,
  delivery_ref VARCHAR(255) NULL,                -- V6: Helm/GitOps 交付引用
  delivered_by VARCHAR(128) NULL,                -- V6: 确认交付人
  delivered_at TIMESTAMP(3) NULL                 -- V6: 确认交付时间
);

-- 6. V7 租户级查询安全红线（V7__tenant_query_guards.sql）
-- uqp_guard_rule 新增 tenant VARCHAR(32) NOT NULL DEFAULT '*'，主键改为 (tenant, data_source, workload)；
-- 分析入口租户规则优先于全局规则（'*'），在线入口固定仅读取全局规则（tenant='*'）。
CREATE TABLE uqp_tenant_query_ceiling (
  tenant                 VARCHAR(32)  PRIMARY KEY REFERENCES uqp_tenant(id) ON DELETE CASCADE,
  trino_max_run_time_sec INT          NULL,
  spark_max_run_time_sec INT          NULL,
  updated_by             VARCHAR(128) NOT NULL DEFAULT 'uqp-console',
  updated_at             TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);

-- 7. V8 资源组按引擎独立并发（V8__per_engine_rg_concurrency.sql）
-- uqp_resource_group 与 uqp_quota_override 均新增 6 个可空列（为空时兼容回退至旧列 max_concurrency / max_concurrency_per_account）：
--   trino_max_concurrency / trino_max_concurrency_per_account
--   spark_max_concurrency / spark_max_concurrency_per_account
--   db_max_concurrency    / db_max_concurrency_per_account

-- 8. 其余分析侧认证与治理表
-- uqp_token_map(token_hash PK, account, first_verified_at, valid_until)
-- uqp_service_account(account PK, tenant, owner_type, owner_id, dept_id, dept_path, workload, status, ...)
-- uqp_resource_group(name PK, tenant, is_default, 按引擎并发与用量限额（含 V8 6 列）, 单查询上限, trino_group（必填）, spark_pool)；租户相关表见 §11.1
-- uqp_query_ceiling(id PK 恒为 1, trino_max_run_time_sec, spark_max_run_time_sec)：全局单查询最长运行默认上限（与 V7 uqp_tenant_query_ceiling 共同构成查询安全红线，§6.4）
-- uqp_trino_backstop(cluster, part, environment, max_concurrency, max_queued, memory_mb, weight, updated_by, updated_at)：
--   Trino Engine 保护上限数值（底层通过 Trino 原生资源组实现，§8.3）；PK (cluster, part)，UNIQUE (environment, part)；
--   每个 Trino Engine 四行，part 为 global、analytic、serving、other；一个 environment 只能属于一个 Trino Engine
-- uqp_sa_token(jti PK, account, level, kid, issued_by, issued_at, expires_at, revoked_at, ...)
-- uqp_person_revocation(account PK, revoked_before, revoked_by, reason, updated_at)
-- uqp_rg_rule / uqp_quota_override(临时提额与租户临时额外并发，含 V8 按引擎并发列，带 expires_at 到期自动恢复) / uqp_spark_pool / uqp_adapter_cap / uqp_guard_rule(含 V7 tenant 列)
-- uqp_allowed_network / uqp_usage_reset_log / uqp_sequence
-- uqp_console_audit(id PK, operator, action, target_type, target_id, detail_json, created_at)：变更记录，detail_json 存改前、改后的值（§6.4）
```

---

## 7 轻量 SQL 解析服务（`uqp-sql-parser`）

职责高度收敛：**仅服务分析网关（`uqp-gateway`）的非 Trino SQL，只做表提取 + 读写类型判定 + 语法安全拦截**（在线网关 `uqp-gateway-serving` 不调本服务，Trino SQL 由网关内置解析器处理）：
- **进程**：Python 3.12 + 锁定版本 `sqlglot`，gunicorn `sync` worker（数 = CPU limit，CPU request 与 limit 相同，免得限流把正常语句拖成超时；`max_requests=10000`），监听 8090（仅 ClusterIP 内网）；
- **单接口 `POST /v1/analyze`**：
  - 请求：`{"dialect":"spark|mysql|clickhouse|doris","sql":"...","defaultSchema":"sales"}`
  - 自我保护：SQL ≤ 512KB、AST 节点 ≤ 10,000、单条按 CPU 时间限时（0.4 秒，每 KB SQL 再加 2 毫秒）；
  - 规则：多语句 → `MULTI_STATEMENT`；表带 catalog 三段前缀 → `CATALOG_PREFIX`；不完整或未知写/DDL/CALL/表函数 → `PARSE_INCOMPLETE` / `UNSUPPORTED_STATEMENT`（`errorMessage` 用中文写明原因）；
  - 状态码：解析超时回 `503`（`PARSE_TIMEOUT`，可重试）；方言不支持回 `400`；请求体超限回 `413`；其余结果都回 `200`，看 `ok`；
  - 成功响应：`{"ok":true,"statementType":"SELECT|INSERT|...","readOnly":true,"tables":[{"schema":"sales","table":"orders","access":"READ"}]}`。

> 注：基于数据平台审计湖表的离线 SQL 模板统计、慢查询分析等非在线衍生能力不影响运行链路，留作后续独立补充，不纳入本期部署与设计范围。

---

## 8 部署、网络与简化证书轮换

### 8.1 双模式网关 Deployment、资源基线与网络隔离

| 项 | 分析网关（`uqp-gateway`） | 在线网关（`uqp-gateway-serving`） |
|---|---|---|
| 镜像与端口 | 同一镜像，8443 收 HTTPS（TLS 1.3 + ECDSA P-256），9404 出 Prometheus JMX 指标 | 同一镜像（`uqp.mode: serving`），8443 收 HTTPS，9404 出指标 |
| 资源基线 | 翻页流式零拷贝单请求仅占 4KB 缓冲，单 Pod 生产默认 **2～4 CPU、4Gi 内存**（`Initial/MaxRAMPercentage=65.0`，DirectMemory 512m） | 无状态中转，单 Pod 生产默认 **1～2 CPU、2Gi 内存**（`Initial/MaxRAMPercentage=65.0`，DirectMemory 384m） |
| JVM 参数 | `-XX:+UseG1GC -XX:+ExplicitGCInvokesConcurrent -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp`，`-javaagent:/usr/lib/trino-gateway/jmx_prometheus_javaagent.jar=9404:/usr/lib/trino-gateway/jmx-exporter.yaml`、`-Dsun.net.inetaddr.ttl=3`（适配 Headless DNS 快速刷新）；`JAVA_TOOL_OPTIONS` 控制堆比例与停顿目标 | 同左（无配置库） |
| 挂载 | `config.yaml`；`/etc/uqp/tls/`（挂载 Secret `uqp-gateway-tls`，**禁用 `subPath`**）；`/etc/uqp/sign`；`/etc/uqp/console-keys`；Kafka 与 SSO 密钥 | `config.yaml`；`/etc/uqp/tls/`（**禁用 `subPath`**）；`/etc/uqp/sign`；`/etc/uqp/console-keys`；`/etc/uqp/internal-api`（`serving` 令牌）；`/etc/uqp/ca`（`uqp-ca-bundle`）；`/var/cache/uqp`（生产每 Pod 使用 `emptyDir`）；`/etc/uqp/serving-hmac`；Kafka 配置 |
| 外部依赖 | 配置库、Redis、Kafka、`uqp-sql-parser`（仅非 Trino） | Console 授权快照、Kafka 审计（不依赖 Redis，Adapter 归属由 `queryId` + Headless `/livez` 解析）。 |
| 扩缩与滚动 | HPA CPU 目标 60%，`scaleDown` 稳定窗 3600s，`maxUnavailable: 0`，`preStop sleep 25`，PDB `maxUnavailable: 10%` | 最少副本按高峰不扩容扛住，`maxUnavailable: 0`，`preStop sleep 25`，可随时安全 HPA 与无中断滚动 |
| 探针 | `livez`: HTTPS 8443 `/trino-gateway/livez`；`readyz`: HTTPS 8443 `/uqp/readyz` | 同左（`readyz` 仅检本地快照与公钥） |

**K8s 内部 Service 与跨集群 mTLS 中转（不用 Ingress / 外网 LB）**：
- **K8s 内部 Service**：`uqp-gateway.uqp.svc.cluster.local:8443` 与 `uqp-gateway-serving.uqp.svc.cluster.local:8443`（均为 `ClusterIP`，**不设** `sessionAffinity`）；
- **K8s `NetworkPolicy`**（按来源 Pod 和端口放行，不能按 URL 路径）：网关 8443 仅放行同集群授权命名空间/工作负载、`console` 与本集群跨集群 mTLS 中转 Pod；9404 仅放行 Prometheus；Adapter 8080 只放行两组网关；Trino 8080 只放行两组网关和 `console`（`console` 只调不用认证的 `/v1/info`）；`console` 的两个内部接口靠各调用方自己的令牌区分（§6.2）；
- **跨集群 mTLS 中转**：远端集群 B 建同名 Namespace 与 Service 指向 B 中转层（对内挂同一 `uqp-gateway-tls`）；A、B 中转层之间用同一内部 CA 签发的 5 年期 Secret `uqp-relay-a-mtls`（`CN=cluster-a-relay`）与 `uqp-relay-b-mtls`（`CN=cluster-b-relay`）建 **mTLS 隧道并校对端 `CN` 白名单**；A 中转层终结 mTLS、保持 `Host` 不变以单向 HTTPS 转发给网关并写 `X-Real-IP`（不得带 `X-Forwarded-*`，否则网关回 406）；中转层头上限 ≥ 256kB、请求体 ≥ 4m、单页 ≥ 16MB 且关大响应缓冲、超时 ≥ 150s。

### 8.2 Adapter、`uqp-usage-meter`、`uqp-sql-parser` 与 `uqp-console`

- **`spark-adapter` / `db-adapter`**：全部部署为 **K8s Deployment + Headless Service（`clusterIP: None`、`publishNotReadyAddresses: true`）**，副本数由公司发布平台/GitOps 管控；容器暴露 8080（Trino 协议与 `/readyz`）与 8090（`/metrics`）；`terminationGracePeriodSeconds` 分别设 `1860`（spark）与 `180`（db）；JVM 带 `--add-opens=java.base/java.nio=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED`（Arrow 读堆外内存，gRPC 与压缩库加载本地库）。
- **`spark-adapter` 内存与并发**：生产每 Pod 16 并发时 request/limit `1~2 CPU / 3Gi`（堆占 50%，`UQP_ARROW_MEMORY_MB=512`，`MaxDirectMemorySize=384m`）；DB Proxy（`uqp-db-adapter`）分析/在线入口实例生产每 Pod 24 并发、`1~2 CPU / 2Gi`（堆占 65%）。
- **`uqp-usage-meter`**：2 副本无状态 Deployment，生产每 Pod `0.5~1 CPU / 1Gi`（堆占 60%），8081 暴露 `/livez`（存活探针，§3.4）与 Prometheus Java 客户端提供的 `/metrics`（含标准 JVM 与进程指标）。
- **`uqp-sql-parser`**：单一 Deployment（仅分析非 Trino），≥ 2～3 副本，生产默认 `2 CPU / 1Gi`（`WEB_CONCURRENCY=2`），8090 暴露接口与 `/metrics`。
- **`uqp-console`**：2 副本 Deployment，生产每 Pod `0.5~2 CPU / 1Gi`（堆占 60%），HTTPS 8443（页面/管理接口/内部只读接口，证书 Secret `uqp-console-tls`），挂载主密钥 `/etc/uqp/master-key/`、签发私钥与内部令牌 `uqp-internal-tokens`。

### 8.3 Trino Engine 配置与保护上限（原生资源组库）

接入已有的 Trino Engine 时，由引擎维护人核对和应用以下配置，UQP 运维提供网关验签公钥、审计主题和资源组库的接入信息。
- `etc/config.properties` 设 `http-server.authentication.type=JWT`、`http-server.authentication.jwt.key-file=/etc/trino/gateway-keys/${KID}.pem`、`http-server.process-forwarded=true`、`http-server.authentication.allow-insecure-over-http=false`、`internal-communication.shared-secret=<secret>`；
- `etc/event-listener.properties` 启自带 Kafka 插件指向 `uqp-audit-trino`（关闭创建事件、裁剪执行计划）；
- `etc/resource-groups.properties` 指向 Trino 原生资源组库（每秒重读），`etc/node.properties` 为各 Trino Engine 设唯一合法 `node.environment`；
- Hive catalog 设 `hive.non-managed-table-creates-enabled=false`，不许建指向已有路径的外部表。

**Trino Engine 保护上限**（底层由 Trino 原生资源组实现）只做单个 Trino Engine 兜底，不分租户：
- 每个 Trino Engine 一棵固定的原生资源组树：`global` 下分 `analytic`、`serving`、`other`。选择器按 `uqp.wl` 落组：`ETL`、`ADHOC`、`AGENT` 落到 `analytic`，`SERVING` 落到 `serving`，其余落到 `other`。
- 一个 Trino 路由组的总并发是组内各 Trino Engine `analytic` 部分之和。
- 数值存在配置库 `uqp_trino_backstop`（§6.5），在 `console` 的「资源池管理 → Trino Engine」页面设置；以它为准，`console` 启动时和每次保存后都把 Trino 原生资源组库对齐。`console` 写 Trino 原生资源组库用单独的数据库账号（Secret `uqp-console-trino-rg`），只能增删改查这个库的行。
- `console` 登记 Trino Engine 时调它的 `GET /v1/info` 读 `environment`（网络上放通 `console` 到 Trino 8080，这个接口不用认证），按它写这个 Trino Engine 的原生资源组树；`environment` 已被别的 Trino Engine 用了就不能登记。
- 内存写绝对值（`memory_mb`），因为 Trino 484 改百分比不会对在用的组即时生效。
- 表由 Trino 首次启动时自己建好，`console` 只写行：持 PostgreSQL 咨询锁在一个事务里写，新 Trino Engine 的原生资源组和选择器一起插入，之后按（`environment`、父组、组名）原地更新；`environment`、`scheduling_policy`、`scheduling_weight` 一律显式写。
- 一行写错，Trino 会一直用旧配置，1 小时后新查询全部失败，所以 `console` 写之前按 Trino 的规则校验。

<a id="certificate-rotation"></a>

### 8.4 简化密钥与证书轮换（1 CA + 4 Secret，5 年期）

<a id="key-rotation"></a>

| 密钥 / 证书 | 托管方式与挂载 | 轮换流程 | 回退 |
|---|---|---|---|
| **网关与 `console` 内部 HTTPS、跨集群 mTLS 证书（1 CA + 4 Secret，无需 `cert-manager`）** | 单一自签内部 CA（ECDSA P-256，10 年，私钥离线/密钥库保管，公钥 `ca.crt` 存 ConfigMap `uqp-ca-bundle`，生产 CLI 的信任来源见 [CLI 证书信任](#cli-trust)）；4 个 5 年期 K8s Secret（**均整目录挂载、禁用 `subPath`**）：① `uqp-gateway-tls`（SAN 含 `uqp-gateway.*` 与 `uqp-gateway-serving.*`，含 `server.pem` 与 `tls.crt`/`tls.key`，供 A 集群网关与 B 集群中转对内共用）；② `uqp-console-tls`（`console` 的 HTTPS 8443，SAN 为 `uqp-console.uqp.svc.cluster.local` 等）；③ `uqp-relay-a-mtls`（`CN=cluster-a-relay`）；④ `uqp-relay-b-mtls`（`CN=cluster-b-relay`） | 收到 `< 30` 天到期告警后：① 用内部 CA 重签 5 年期叶子证书 → ② `kubectl apply` 覆盖对应 Secret（kubelet 约 1 分钟刷盘）→ ③ Airlift 热加载或 `kubectl rollout restart`（`maxUnavailable: 0`）无中断生效，中转层热重载；根 CA 10 年轮换采用双根 `ca.crt` 过渡 | `kubectl apply` 恢复上一版 Secret 并重载 |
| 转发签名密钥（§2.1） | 网关私钥 `/etc/uqp/sign/<kid>.key`；Trino/Adapter 公钥 `/etc/trino/gateway-keys/<kid>.pem` | ① 先放新公钥 K2 至全部 Trino 与 Adapter（约 1 分钟生效）→ ② 网关切 `active-kid=K2` 并滚动 → ③ 300 秒后撤 K1 | ③ 之前切回 K1 |
| `console` 签 Token 密钥 | `console` 私钥；分析网关与在线网关 `/etc/uqp/console-keys/<kid>.pem` | ① 放新公钥进两组网关目录并滚动 → ② `console` 切 `active-kid` → ③ 旧 token 过期或重签后撤旧公钥 | ③ 之前切回 |
| `console` 数据源加密主密钥 | K8s Secret 挂到 `/etc/uqp/master-key/`（`v<N>.key`，`active-version` 指当前版本；或对接 KMS） | 加 `v(N+1).key`、把 `active-version` 改成 N+1 后重启 `console`：启动时把旧版本加密的凭据全部重加密，日志写明完成后再删旧文件；会话签名密钥由当前主密钥派生，轮换后管理员要重新登录 | 删旧文件前把 `active-version` 改回 |
| 在线入口 `queryId` HMAC 密钥 & SCS 共享 token | `uqp-gateway-serving` Secret（支持双密钥验签过渡）；`spark-adapter` Secret（建会话重读）与 SCS 启动参数 | 在线入口 HMAC 先加新键验签再切签发；SCS token 协同平台重启窗口切换 | 切回旧 Secret |

---

## 9 可观测性与测试

### 9.1 指标与告警

所有指标标签均为有界枚举或 `cid`，严禁将 SQL、异常原文或账号打入标签：

| 指标 | 类型 | 来源 | 说明 |
|---|---|---|---|
| `uqp_request_duration_seconds{entry,method}` | Histogram | 网关两组 | 网关耗时（`entry=analytic\|serving`），桶 `[0.002, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 120]` |
| `uqp_auth_failed_total{entry,reason}` | Counter | 网关两组 | 401/403 失败计数 |
| `uqp_rejected_total{entry,stage,reason}` | Counter | 网关两组 | 拒绝计数 |
| `uqp_slot_admitted_total{meter}` / `uqp_slot_bypassed_total` / `uqp_slot_released_total{trigger}` | Counter | 分析网关 | `trigger` 为 `head_peek`（流头 4KB 窥探到终态）、`cancel`、`not_accepted`、`meter_fallback`（由 `uqp-usage-meter` 计） |
| `uqp_head_peek_total{result}` | Counter | 分析网关 | 4KB 流头窥探结果：`has_next`、`terminal`、`unknown` |
| `uqp_usage_meter_processed_total{meter,result}` | Counter | `uqp-usage-meter` | `result` 为 `ok`、`duplicate`、`skipped`、`stale`（完成日已出 7 天窗口）、`parse_error`、`redis_error`（Redis 回数据错误，丢弃） |
| `uqp_usage_meter_lag_seconds` | Gauge | `uqp-usage-meter` | 当前消费事件时间与当前时间差（监控异步记账延迟） |
| `uqp_usage_meter_redis_retries_total` | Counter | `uqp-usage-meter` | Redis 调用失败、退回重试的次数 |
| `uqp_serving_snapshot_age_seconds` | Gauge | 在线网关（`uqp-gateway-serving`） | 距上次成功同步只读快照的秒数 |
| `uqp_config_age_seconds{kind}` / `uqp_audit_dropped_total{source}` | Gauge / Counter | 网关、Adapter | 配置新鲜度与审计丢弃量 |
| `uqp_config_reload_failures_total` / `uqp_config_problems` | Counter / Gauge | 分析网关 | 有表没读成的加载次数；上次加载跳过的问题行数 |
| `uqp_adapter_running_queries{cid}` / `uqp_adapter_rejected_total{cid}` / `uqp_adapter_draining` | Gauge / Counter | Adapter | 并发、满载拒单与排空状态 |
| `uqp_parser_duration_seconds{dialect}` / `uqp_parser_requests_total{dialect,result}` | Histogram / Counter | `uqp-sql-parser` | 非 Trino 解析耗时与结果 |

核心告警：

| 条件 | 级别 | 处理 |
|---|---|---|
| 401 占比 > 5% 持续 5 分钟，或 `uqp_adapter_signature_failed_total` 增加 | 紧急 | 检查统一登录、`console` 公钥或转发签名密钥与时钟（§8.4） |
| 在线网关查询 p99 超过目标或 5xx > 1% | 紧急 | 排查在线入口 DB Proxy（`uqp-db-adapter-serving`）连接池与目标库慢查询 |
| 分析网关 POST 5xx > 1%（> 10% 持续 5 分钟升级紧急） | 工单 / 紧急 | 排查后端集群、依赖服务 503 与连接池排队 |
| `uqp_usage_meter_lag_seconds > 300` 持续 10 分钟 | 工单 | 排查 `uqp-usage-meter` 消费积压或 Redis 故障（释放占位不受影响） |
| `uqp_config_age_seconds > 120`、`uqp_config_reload_failures_total` 增加，或 `uqp_serving_snapshot_age_seconds > 300` | 工单 | 排查配置库或 `console` 快照接口（服务已自动用本地缓存兜底） |
| `uqp_audit_dropped_total` 持续增加 5 分钟 | 工单 | 排查 Kafka 集群与网络 |
| 内部 HTTPS 或跨集群 mTLS 证书剩余有效期 `< 30` 天 | 工单 | 按 §8.4 用内部 CA 重签并更新对应 K8s Secret 无中断轮换 |

### 9.2 扩展点契约测试与关键 E2E 用例

**内核扩展点契约测试（随上游升级必跑）**：

| 编号 | 契约验证项 |
|---|---|
| F1 无库启动 | `dataStore == null` 时 `uqp-gateway-serving` 正常启动，不触发 Flyway 与 JDBC 初始化，`/uqp/readyz` 回 200 |
| F2 转发签名注入 | `ProxyServerModule` 绑定自定义 `UqpForwardJwtSigner` 生效，且普通 HTTPS 客户端不触发客户端证书校验 |
| F3 路由拦截与禁回退 | `ProxyRequestInterceptor.beforeRoute` 改写头与直达 Headless Adapter 生效；`shouldRecordQueryHistory=false` 不写 `query_history`；Trino 未知 `queryId` 翻页回 404 不回退默认组 |
| F4 流式零拷贝与 4KB 窥探 | 发送大结果页、有后续页的响应、终态页和错误响应 | 大页流式传输。分析网关对明确还有后续页的查询续租，对确认的终态页释放占位。非 200 与前缀不足时保留占位。 |

**关键端到端（E2E）用例**：

| 编号 | 场景 | 核心预期 |
|---|---|---|
| E1 分析全链路 | 人 token（`POST /uqp/v1/token` + 12h 有效）与服务账号经 `bd-cli`/JDBC 查 Trino/Spark/MySQL（同集群 + 跨集群 mTLS） | 认证、表权限、资源组、流式翻页、跨集群 `nextUri` 全部通过；审计提交与完成记录按 `queryId` 关联 |
| E2 占位与异步用量 | 故意暂停 `uqp-usage-meter` 30 秒，整点高并发跑百毫秒短查询；再恢复消费者并重放同一 Kafka 消息 | 暂停期间占位经 4KB 流头窥探**当场释放、零假 429**；恢复后用量精准累加且重放按 `uqp:metered:{rg}:<queryId>` 幂等不双扣 |
| E3 在线入口降级 | 保持在线网关与原 Proxy（Adapter）存活，停 Redis 后通过另一网关副本取原查询页，同时提交新的 Proxy 查询 | 原有查询可通过组内发现取页，新 Proxy 查询登记失败返回 503。另验在线入口快照授权、越权 CID 和只读约束。 |
| E4 数据源 `cid` 自管与改密 | 在 `console` 新增 `cid=501`（配分析与在线只读双账号）并修改密码，调用方全程只传 `cid=501` | 30 秒内 `bd-cli --cid 501` 与在线入口查询自动生效；改密后 `db-adapter` 自动重建连接池无需重启 |
| E5 Adapter Deployment 排空 | K8s 缩容/滚动 `uqp-spark-adapter`，同时维持一条 60 秒翻页查询 | `/readyz` 置 503 后 10 秒内不再接新查询，在跑查询经 Headless DNS 正常翻页完成，排空后 Pod 退出 |
| E6 `bd-cli` 全功能 | `bd-cli catalogs`、`bd-cli --cid 30 --agent`（写语句 + 超 200 行查询）、`bd-cli history top`、`save`/`run`/`export`/`import` | 信任现场配置的 CA；写语句被拒 `READ_ONLY_MODE`；超 200 行截断落盘并出警示；SQLite 本地历史与书签按频次×近期度准确推荐 |
| E7 租户 | 租户 A、B 的允许清单都有同一个 Trino 路由组和 Spark Engine；A 的 Trino 配额为 2，同时跑 3 个较长的 Trino 查询；租户管理员登录 `console` | A 的第 3 个 Trino 查询回 429 `TENANT_QUOTA_FULL`，A 的 Spark 查询和 B 的查询照常；资源组选允许清单以外的 Trino 路由组或 Spark Engine 时保存被拒；租户管理员看不到别的租户的资源组，改别的租户的组、规则或 token 回 403；改部门归属后 30 秒内新查询按新租户计 |

<a id="failure-matrix"></a>

### 9.3 依赖故障与恢复

| 故障 | 对请求与状态的影响 | 恢复条件 |
| --- | --- | --- |
| 外部 Trino 路由服务超时或不可用 | 网关在超时预算内（默认 150 ms）回退到经过校验的静态 Trino 路由组。 | 恢复选择器后核对策略与回退审计。 |
| Console 不可用 | 停止配置变更与审批。分析网关可继续使用已加载的配置。在线网关需要可用的授权快照，首次启动且没有本地快照时无法接流。 | 恢复 Console 后核对快照刷新和依赖其凭据的 Proxy。 |
| 自建 Redis 主库不可用 | 生产副本确认生效时，需要占位的新请求可能返回 503，Meter 保留 Kafka 位点重试。在线入口和已有 Proxy 查询的取页独立于 Redis。 | Sentinel 选主且有副本可确认写入后验证准入及原消费组位点。三个数据实例同时丢失时按[冷恢复流程](redis-sentinel-production.md#全冷恢复与保证范围)对账。 |
| Kafka 中断或发送超时 | Kafka 已接收的完成事件可在恢复消费后幂等补计。生产者发送失败或缓冲超时可能漏投，Meter 无法从原主题找回未写入的记录。 | 核对发送失败、分区位点和计量标记。对缺失事件，从已留存的独立收据或可信完成记录补录并对账。[用量归档与补录](../uqp-platform/deploy/usage-archive/README.md) |
| Proxy 进程退出 | 该进程持有的游标和已缓冲的结果页随之丢失。 | 网关确认归属进程消失后按[分页协议](#proxy-page-ownership)返回状态，由调用方判断是否安全重提。 |
| SQL 解析服务不可用 | 需要外部解析的非 Trino 分析查询在无可用缓存时返回 503，Trino 和在线入口使用各自的本地处理路径。 | 恢复解析服务副本并验证解析请求。 |

---

## 10 `bd-cli` 客户端

`bd-cli` 基于官方 `trino-cli` 484 源码（`trinodb/trino` 的 `client/trino-cli` 模块，字节码目标 Java 11）二次开发，单工具覆盖人工大数据处理（交互式 REPL、实时进度条、`--file`、12 种输出格式、大结果流式导出）与 AI Agent 批处理调用，并内置个人本地查询历史与常用书签（“越用越好”）。

### 10.1 源码改造架构与上游最小插桩

遵循高内聚、低耦合原则，**全部自研逻辑收拢在独立包 `io.trino.cli.bd.*`**，上游原文件只留 5 处极小插桩点（总上游 diff 控制在 ~100 行以内，降低跟随 Trino 485+ 升级的合并成本）：

| 上游文件 | 最小插桩内容 |
|---|---|
| `Trino.java` | 配置文件查找顺序改为 `$BD_CLI_CONFIG` → `$BD_CLI_HOME/config`（默认 `~/.bd-cli/config`）→ 兼容 `~/.trino_config`，用第一个存在的文件、不合并；在 Picocli 根命令注册 `catalogs`、`history`、`save`、`run`、`rerun` 子命令；报错优先显示网关给的原因，连接、TLS、HTTP 拒绝类报错隐藏内部主机名和地址 |
| `ClientOptions.java` | ① `SERVER_DEFAULT` 改为内置网关 K8s 内部 HTTPS 地址（`https://uqp-gateway.uqp.svc.cluster.local:8443`）；② 以 picocli mixin（`BdOptions`）新增 `--cid <id>`（数字映射为 `c<cid>`，Trino 数据源映射为它登记的第一个 catalog，取自缓存的 `GET /uqp/v1/catalogs`；非数字按 catalog 名用；与 `--catalog` 互斥，调用方不感知连接与密码）、`--read-only`、`--max-rows`、`--max-cell-chars`、`--max-output-bytes`、`--output-file`、`--agent`、`--session-id`；③ 帮助里隐藏 `--server`、`--network-logging` 与 URL 参数（仍可用） |
| `Console.java` | 启动时调 `BdCli.prepare`：应用上面的选项，地址和 token 在命令行与配置文件都没给时取 `BD_CLI_SERVER`、`BD_CLI_TOKEN`，并应用网关 TLS 信任设置（`BdTlsSupport`）；交互提示符 `PROMPT_NAME` 改为 `bd`（如 `bd:c30.sales>`）；REPL 交互命令扩展支持 `CATALOGS`、`HISTORY`（取代上游的输入历史列表）、`SAVE`、`RUN`、`RERUN`、`CID <id>`，都以 `;` 结尾；每条语句结束（含提交即被拒）由 `BdAgentGuard` 写本地历史和 Agent 摘要行 |
| `Query.java` | 输出经 `BdAgentGuard` 包一层，按行数、单元格、字节截断；到上限时，有 `--output-file`（或 Agent 落盘文件）就继续流式写全量结果，否则立即调 `client.close()` 触发 `DELETE nextUri` 取消后端并释放网关占位 |
| `TableNameCompleter.java` | 检测到当前 catalog 为非 Trino（如匹配 `c\d+` 或本地缓存的目录引擎非 `TRINO`）时跳过后台 `SHOW FUNCTIONS` 与 `information_schema` 补全探测，避免产生无意义拒绝日志 |

独立包 `io.trino.cli.bd.*` 的 4 个核心类：
- <a id="cli-trust"></a>**`BdTlsSupport`** 合并 JVM 默认信任库与 `BD_CLI_CA_FILE` 提供的证书，后者未配置时可读 `/etc/uqp/ca/ca.crt`。显式 `--truststore-path` 或 `--use-system-truststore` 使用选定信任库。可选本地构建配置能嵌入 `uqp-ca.crt`，生产发行包检查 JAR 不含该证书。
- **`BdCatalogClient`**：调用网关 `GET /uqp/v1/catalogs`（§2.3），本地缓存目录映射 `[{cid, catalog, name, engine, dialect}]`，支撑 `bd-cli catalogs [--output-format JSON]`，让 AI Agent 写 SQL 前准确确认各 `cid` 所属方言，同时供 `--cid` 换 catalog 和历史记录回填 `engine`。
- **`BdAgentGuard`**：开启 `--agent` 时自动应用以下默认护栏（均可显式参数覆盖，其中只读头只可收紧）：
  - 注入 `X-Uqp-Read-Only: true`（网关侧 §2.4 强制拒绝一切写语句）；`source` 设为 `bd-cli-agent`，`clientInfo` 带入 `--session-id`；
  - 强制 `--output-format JSON`（每行一条 JSON，沿用上游 `JsonPrinter`）、`--progress=false`、`--theme NONE`、`--disable-auto-suggestion`、`--pager ""`；
  - 三道输出截断：默认 `--max-rows 200`、单单元格超 `--max-cell-chars 500` 截断标 `...[truncated]`（只截文本单元格，数组、map、row 只受字节上限约束）、总 stdout 超 `--max-output-bytes 65536`（64KB）截断；开了截断时 `--max-buffered-rows` 降到 `max-rows+1`（最多 1000），到上限能及时取消；触发截断时自动将完整结果流式写入 `~/.bd-cli/tmp/<queryId>.jsonl`（权限 `0600`，24 小时后清理），并在末行输出结构化元信息 `{queryId, cid, engine, elapsedMs, rowCount, truncated, outputFile, warning}`，失败时另带 `error{code, message}`（`code` 取网关报错开头方括号里的明细码，没有就取 Trino `errorName`）；`rowCount` 是结果总行数——当 `truncated=true` 时显式警示 Agent 禁止基于截断结果做汇总结论。
- **`BdHistoryStore` & `BdHistoryCommand`**：见 §10.2。

### 10.2 个人本地查询历史与常用书签（SQLite）

本机维护单文件 SQLite 历史库（路径 `$BD_CLI_HOME/history.db`，默认 `~/.bd-cli/history.db`，权限 `0600`）：
- **并发与可靠性**：本地磁盘开启 `PRAGMA journal_mode=WAL` + `busy_timeout=3000`；NFS 等网络文件系统自动退回 `PRAGMA journal_mode=DELETE`。**写入失败只打 warn 到 stderr，绝不阻断或拖慢主查询返回。**
- **安全与容量红线**：绝不记录 token、密码或查询结果集；单条 SQL 超 64KB 截断保存并置 `sql_truncated=1`；流水表只留 90 天内最新的 10,000 条（每写 100 条同步清理一次；收藏书签永不自动清理）。

```sql
CREATE TABLE IF NOT EXISTS query_history (
  id             INTEGER PRIMARY KEY AUTOINCREMENT,
  executed_at    INTEGER NOT NULL,
  query_id       TEXT,
  cid            TEXT    NOT NULL,
  schema_name    TEXT,
  engine         TEXT,
  tables_hint    TEXT,
  sql_text       TEXT    NOT NULL,
  sql_hash       TEXT    NOT NULL,
  sql_truncated  INTEGER NOT NULL DEFAULT 0,
  status         TEXT    NOT NULL,                 -- SUCCEEDED / FAILED / CANCELED
  error_code     TEXT,
  error_msg      TEXT,
  elapsed_ms     INTEGER,
  row_count      INTEGER,
  truncated      INTEGER NOT NULL DEFAULT 0,
  caller         TEXT    NOT NULL DEFAULT 'human', -- human / agent
  session_id     TEXT
);
CREATE INDEX IF NOT EXISTS idx_hist_time     ON query_history(executed_at DESC);
CREATE INDEX IF NOT EXISTS idx_hist_cid_time ON query_history(cid, executed_at DESC);
CREATE INDEX IF NOT EXISTS idx_hist_hash     ON query_history(sql_hash, status);

CREATE VIRTUAL TABLE IF NOT EXISTS query_history_fts USING fts5(
  sql_text, tables_hint, content='query_history', content_rowid='id'
);  -- 由 query_history 的 AFTER INSERT / AFTER DELETE 触发器保持同步

CREATE TABLE IF NOT EXISTS saved_query (
  name         TEXT    PRIMARY KEY,
  cid          TEXT    NOT NULL,
  schema_name  TEXT,
  engine       TEXT,
  sql_text     TEXT    NOT NULL,                   -- 支持 ${var} 变量占位
  description  TEXT,
  tags         TEXT,
  use_count    INTEGER NOT NULL DEFAULT 0,
  last_used_at INTEGER,
  created_at   INTEGER NOT NULL,
  updated_at   INTEGER NOT NULL
);
```

核心子命令（均支持 `--output-format JSON`）：

| 命令 | 作用 |
|---|---|
| `bd-cli catalogs` | 调网关 `GET /uqp/v1/catalogs`，列出开放 `cid`/catalog 与引擎方言 |
| `bd-cli history [--cid c30] [--status ok\|fail] [--search orders] [--limit 20]` | 查最近历史或经 FTS5 按表名/关键词全文检索 |
| `bd-cli history top [--cid c30] [--table orders] [--days 30] [--limit 10]` | 按「使用频次 × 近期衰减（半衰期 14 天）」推荐本人高频成功 SQL 与常用表（JSON 输出为 `{queries, tables}`） |
| `bd-cli rerun <id> [--dry-run]` | 还原原 `cid` 与 `schema` 重跑历史查询 |
| `bd-cli save <name> (--from <id> \| --sql <SQL> [--cid …] [--schema …]) [--desc "…"] [--tags …]` | 固化常用书签（永不淘汰） |
| `bd-cli run <name> [--var dt=2026-11-30] [--dry-run]` | 运行书签替换变量并累加 `use_count` |
| `bd-cli history export <file>` / `import <file>` | 导出书签和成功的历史；导入时较新的书签覆盖旧的，已有的历史跳过（用于换机或无状态容器迁移） |

### 10.3 构建裁剪、AppCDS 加速与容器持久化

- **体积裁剪**：`trino-cli` 484（JDK 25 编译、bytecode release 11，运行时需 Java 11+）；Maven Shade 打包过滤裁剪 `sqlite-jdbc` 非目标架构原生库，仅留 `Linux/x86_64` 与 `Linux/aarch64`（整包约 18MB），CI 针对目标镜像校验 `glibc` 兼容性。
- **AppCDS 加速**：镜像构建阶段生成 `/usr/lib/bd-cli/bd-cli.jsa`，启动脚本默认启用 `-XX:TieredStopAtLevel=1 -XX:SharedArchiveFile=/usr/lib/bd-cli/bd-cli.jsa`，简单命令（如 `--version`、`history`）启动约 0.5 秒；首个查询还要拉数据源目录、建 TLS 连接、打开 SQLite，约 1～1.5 秒（JDK 25 镜像可用 AOT Cache 进一步压缩）。
- **无状态容器持久化**：云端开发机默认写持久化 `~/.bd-cli/history.db`；无状态 Agent 容器通过挂载 PVC 至 `$BD_CLI_HOME` 或任务起止 `import/export` 留存个人历史。
- 切换 bd-cli 版本前，退出客户端并备份整个 `$BD_CLI_HOME`。需要交替使用新旧版本时，为每个版本指定独立的 `BD_CLI_HOME`，避免旧版保存书签时留下过期的 catalog。

---

## 11 租户

本章给出配置库约束、租户解析和 Console 请求边界。配额计数见[原子脚本](#quota-scripts)。

### 11.1 数据结构与保存校验

```sql
-- 租户；公共租户 id='public' 始终存在，不能删，也不能指派租户管理员
CREATE TABLE uqp_tenant (
  id             VARCHAR(32)  PRIMARY KEY,         -- ^[a-z][a-z0-9_]{1,31}$，用于 Redis 键
  name           VARCHAR(128) NOT NULL,            -- 显示名
  trino_quota    INT          NOT NULL DEFAULT 0,  -- Trino 配额：最多同时跑几个业务表查询，0 表示不能跑
  spark_quota    INT          NOT NULL DEFAULT 0,  -- Spark 配额，同上
  vip_tier       VARCHAR(8)   NOT NULL DEFAULT 'NONE' CHECK (vip_tier IN ('NONE', 'P0', 'P1', 'P2')),
  isolation_json TEXT         NOT NULL DEFAULT '{}', -- 6 维隔离模式 JSON（控制台表单仅暴露 SHARED / DEDICATED，后端保留历史 VIP_ELASTIC 兼容；标签本身仅声明，网关不直接读取；独占网关由 uqp_tenant_gateway + uqp.owner-tenant 生效，见 concepts.md §9）
  updated_by     VARCHAR(128) NOT NULL,
  updated_at     TIMESTAMP(3) NOT NULL
);

-- 租户管理员；一个账号可管多个租户
CREATE TABLE uqp_tenant_admin (
  tenant   VARCHAR(32)  NOT NULL,
  account  VARCHAR(128) NOT NULL,
  PRIMARY KEY (tenant, account)
);

-- 账号归属：按部门（含下级）或单独指定某人；一个部门、一个人只能归一个租户
CREATE TABLE uqp_tenant_member (
  kind    VARCHAR(8)   NOT NULL,  -- DEPT / PERSON
  value   VARCHAR(128) NOT NULL,  -- HR 的部门编号（如 D12，HR 改编号时这里要跟着改）或人的账号
  tenant  VARCHAR(32)  NOT NULL,
  PRIMARY KEY (kind, value)
);

-- 允许清单：租户能用哪些 Trino 路由组和 Spark Engine，只管能不能用、不配数
CREATE TABLE uqp_tenant_allow (
  tenant  VARCHAR(32) NOT NULL,
  kind    VARCHAR(8)  NOT NULL,  -- TRINO / SPARK
  target  VARCHAR(64) NOT NULL,  -- Trino 路由组名 / Spark Engine 名
  PRIMARY KEY (tenant, kind, target)
);
```

`uqp_resource_group` 与 `uqp_service_account` 各有一列 `tenant VARCHAR(32) NOT NULL DEFAULT 'public'`（§6.5）。

> **诚实现状说明（详见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状)）**：
> - `uqp_tenant.isolation_json` 的 6 维隔离策略（`gatewayAnalytic`、`gatewayServing`、`dbAnalytic`、`dbServing`、`spark`、`trino`）本身仍为**治理声明标签**，分析网关与在线网关均不直接读取该 JSON；控制台隔离表单已收口为可落地的「共享 / 独占」（`SHARED` / `DEDICATED`）两档（不再暴露无运行态语义的 `VIP 弹性` / `VIP_ELASTIC`，后端仅保留历史数据兼容），勾选 Trino Engine 独占也不会自动拆分路由组。实际运行态隔离分别通过**独占网关双向门禁**（`uqp_tenant_gateway` + `uqp.owner-tenant` + Helm `dedicatedGateways`，覆盖分析入口与在线入口）、**租户允许清单**（`uqp_tenant_allow`）与**独占 Proxy 组归属**（`uqp_adapter_group.owner_tenant`）生效。
> - `uqp_tenant.vip_tier` 仅透传给 Trino（`uqp.vip=<tier>`）与外部路由服务（`X-Uqp-Vip-Tier`），本平台内置 Trino Engine 保护上限不按 `uqp.vip` 提权。

`console` 保存时校验：
- 每个租户始终恰有一个默认资源组，租户在时它不能删、不能迁走；所以人员归属和服务账号指向的租户都有默认资源组。
- 分组规则的优先级在租户内唯一；资源组名全平台唯一。
- 每个资源组都有 `trino_group`；它的 `trino_group`、`spark_pool` 必须在本租户的允许清单里，还被本租户资源组用着的清单项不能删。所以只用 Spark 的租户也要在清单里放一个 Trino 路由组（Trino 配额可以是 0）。

新建、迁移和删除（平台管理员做，照常跑上面的校验）：
- 新建：一次保存写好租户、管理员、两个配额、允许清单和默认资源组（预填平台默认值）；
- 迁移：服务账号、资源组（连同它的规则）可以迁到别的租户，token 和已计用量都不变；
- 删除：没有人员归属和服务账号后才能删，删时一并删掉它的规则、资源组、管理员和允许清单；人员归属删掉后，这些人按 §11.2 归到上级部门的租户或公共租户。

<a id="tenant-resolution"></a>

### 11.2 定租户（分析网关）

- 网关用配置快照里的 `uqp_tenant_member` 和服务账号的 `tenant` 列定租户（§2.1）；允许清单在 `console` 保存资源组时强校验，并在分析网关启用 Trino 路由策略时作为动态路由护栏校验候选路由组（§2.5）。
- 服务账号取它的 `tenant`。人先查 `PERSON` 归属（不用问 HR）；没有再从 `deptPath` 最深一级往上找第一个有 `DEPT` 归属的部门；都没有，或 HR 查不到这个人，就归 `public`。

### 11.3 `console`

- **角色**：
  - 平台管理员：`UQP_CONSOLE_ADMINS`；
  - 租户管理员：`uqp_tenant_admin`，登录时和每次请求都按库里当前名单判断，撤掉立即生效；
  - 离职流程用专用凭据，只能按人吊销；
  - 内部令牌只开 `/internal/v1/**`，不算管理员；
  - 其余账号不能登录。
- 各管理操作按角色和对象归属授权。完整矩阵见[角色与权限](concepts.md#8-角色与权限矩阵)。
- **请求里的租户与边界**：列表和新建按路径或参数中的租户授权，修改和删除按库中对象归属授权。非平台管理员不可见 `public`。租户管理员直接修改默认资源组配额返回 `403 PLATFORM_ADMIN_ONLY`，为默认组设置组内临时覆盖返回 `403 DEFAULT_RG_PROTECTED`。自定义组临时提额不得突破租户总配额与默认组用量、DB 并发上限。
- **管理接口**：
  - 租户与 HR：`GET/POST/PUT/DELETE /api/v1/tenants`（含 `vipTier`、`isolation`、`dedicatedGateways`）、`PUT/DELETE /api/v1/tenants/{id}/gateways/{mode}`（登记/解绑独占网关）、`GET /api/v1/hr/lookup?account=`；
  - 路由与分组（Trino 路由策略与分组规则）：`GET/PUT /api/v1/trino-routing`、`POST /api/v1/trino-routing/dry-run`、`/api/v1/rules`；
  - 审批闭环与交付跟踪（V5/V6）：`GET/POST /api/v1/approvals`、`POST /api/v1/approvals/{id}/approve|reject|deliver|cancel`；
  - 资源池与查询安全红线：Trino 路由组与 Trino Engine 保护上限、Spark Engine 与 `POST /api/v1/spark-pools/probe`、Proxy 组（`GET/POST/PUT /api/v1/adapter-groups`、`DELETE /api/v1/adapter-groups/{name}`，含 `ownerTenant`）、全局与租户级直连库保护规则及单查询最长运行上限（V7）、数据源（含 `authorizedTenants`，直连库双用途加密凭据，Spark 连接由 Spark Proxy 部署配置管理）；
  - 用量与审计：用量查询/清零/强制释放并发、对象级变更记录与回退。
- 前端保留旧深链路由。页面与角色的导航、按钮和审批交付步骤见[控制台操作手册](console-user-manual.md)。四类申请的自动生效条件和待交付状态见[审批状态表](concepts.md#71-四类审批申请处理行为)。
