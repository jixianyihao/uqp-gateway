# UQP 企业级湖仓数据平台架构

<a id="architecture-overview"></a>

## 用户如何使用平台

同事分享一条查询后，接收人可以在 Workspace 中按自己的权限运行。工程师也可以在作业里引用它。使用查询、读写业务表、提交作业和查看日志分别需要相应授权。

```mermaid
flowchart LR
  User["业务人员与分析师"] --> WS["Workspace 工作台"]
  User --> Agent["智能体"] --> CLI["bd-cli"]
  CLI -->|保存和读取查询定义| WS
  CLI -->|执行 Trino SQL| GW["分析网关"]
  WS -->|交互式 SQL| GW
  GW --> TR["Trino 集群"] --> Cat["Catalog 与外部数据源"]
  Eng["数据工程师"] --> WS
  WS -->|直接执行 Spark SQL| SC["Spark Connect"]
  WS -->|提交作业与查询运行状态| AF["企业共享 Airflow"]
  AF -->|企业已有批处理 DAG| K8S["Kubernetes 原生 Spark"]
  Ops["平台与租户管理员"] --> CON["Console"]
  CON -.->|租户与配额| WS
  CON -.->|资源组与路由配置| GW
  GW -.-> AUTH["企业权限中心"]
  WS -.->|Spark 表授权| AUTH
  TR -->|完成事件| K["Kafka"] --> Meter["用量计量服务"]
```

实线表示用户操作、执行请求或事件传递，虚线表示配置或授权依赖。图中的 Airflow、Trino 集群、Spark Connect 和 Kubernetes 批处理环境由企业提供。生产接入使用已有 DAG，具体执行身份、参数和任务映射需在现场核对。

## 同一份查询，三种使用方式

| 目的 | 谁来执行 | 权限与结果 |
| --- | --- | --- |
| 智能体问数后保存查询 | 智能体以个人凭据调用 bd-cli。运行 SQL 走分析网关，保存定义调用 Workspace 资产接口。 | 智能体只读。启用个人资产接口后，同账号、同租户可在网页找到已保存的查询。聊天记录和执行结果不会随定义共享。 |
| 同事在网页复用 | Workspace 先检查查询访问权。重新运行 Trino SQL 时，网关按当前执行人授权。 | 打开链接不会执行 SQL。查看者需要自己的源表读权限。 |
| 工程师提交 ETL | Workspace 校验作业权限、引用查询和全部 SQL 节点，再按配置交给 Airflow。 | 提交时按实际操作校验源表 READ 和目标表 WRITE。查看运行记录需要作业访问权，查看脱敏日志还需要日志权。 |

[跨端查询与保存](workspace-cli.md) · [作业和日志授权](workspace-job-access.md) · [当前表授权规则](table-authorization.md) · [角色与目标权限规格](architecture/workspace-permissions.md)

<a id="query-sequence"></a>

## 计算和权限边界

**Trino 分析。** 网关对业务 SQL 做语法和表访问分析，按当前账号核对表授权，匹配租户资源组，再选择 Trino 路由组并检查并发和用量。分页沿用原查询路由。计算完成后，计量服务消费完成事件并更新在线用量。上游需配置对应事件投递。

外部库通过 Trino Catalog 接入。例如，[本地 Trino 配置](../uqp-platform/deploy/k8s-local/infra/04-trino.yaml)把 MySQL 暴露为 Catalog，访问它时使用 Trino SQL。分析网关拒绝非 Trino 类型的直接执行请求，错误码为 `TRINO_ONLY`。仅在 Console 登记数据库类型不会创建新的执行路径。

**Spark 交互开发。** Workspace 按配置直连 Spark Connect。两条 SQL 路径都使用 [TableAuthorizer](../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)，同一张业务表在两端必须映射到一致的企业权限标识。Workspace 有独立的 Spark 并发控制。配置 Trino 资源组不会改变 Kubernetes 批处理资源。

**批处理。** 共享 Airflow 负责调度，企业现有 Spark 作业在 Kubernetes 按需申请算力。当前支持手动提交、运行跟踪和日志访问。按生产交接约定，Airflow 接受的同一版本在排队、执行和技术重试时不回查个人表权限。变更 SQL、表或执行身份需要重新提交。周期发布、补跑和生产 DAG 的验收范围见[接入设计](architecture/airflow-integration.md)和[实施计划](superpowers/plans/2026-12-12-airflow-governance.md)。

<a id="external-dependencies"></a>

## 部署与运行责任

| 部署单元 | 职责 | 依赖和接入 |
| --- | --- | --- |
| [分析核心](../uqp-platform/deploy/k8s-production/chart) | Gateway 负责 Trino 查询，Console 负责治理，Usage Meter 负责用量计量。 | 连接配置库、Redis、Kafka、企业身份和权限中心以及 Trino 集群。 |
| [工作台](../uqp-platform/deploy/k8s-workspace-production/chart) | Workspace 提供分析资产、作业、运行与日志入口。工作台数据库和核心配置库分开管理。 | 连接分析网关和 Console，按需配置 Spark Connect、JupyterLab、Airflow 和个人查询接口。 |
| [本机联调](../uqp-platform/deploy/k8s-local/README.md) | 用本地样例验证前端、服务和引擎之间的调用。 | 演示 DAG 可以显式启用个人会话回调。生产使用企业 DAG 与执行身份。 |

增加部门时优先在 Console 配置租户归属、资源组和配额，在 Workspace 授予项目与作业访问权。不同部门可以共用计算和调度系统。3,000 人指规划中的注册用户规模，容量验证还要测量高峰活跃人数、查询到达率和作业时长。

<a id="component-sources"></a>

## 从代码核对实现

| 要核对的行为 | 源码 |
| --- | --- |
| 查询目录、Trino 请求与执行检查 | [目录接口](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpPlatformResource.java) · [请求处理](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) |
| 工作台与网关之间的交互 | [Trino 请求](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/gateway/TrinoStatementBridge.java) · [表授权接口](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpAuthorizationResource.java) |
| 作业和 Spark | [作业提交](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/EngineeringService.java) · [Airflow 客户端](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/AirflowClient.java) · [Spark 直连](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/SparkEtlClient.java) |
| 治理及用户入口 | [Console](../uqp-platform/uqp-console) · [统一前端](../uqp-platform/uqp-sql-editor) · [bd-cli](../uqp-platform/bd-cli) · [计量](../uqp-platform/uqp-usage-meter) |

## 历史设计与迁移参考

以下章节记录旧版协议、配置与运维细节，供排查存量环境和迁移使用。当前部署已移除独立在线网关、Spark 与数据库 Adapter、外置 SQL Parser。历史示例中的端口、代理路由、快照和验收流程不适用于新部署。

<details>
<summary>展开旧版多引擎代理设计与接口记录（第 1 至 11 章）</summary>

## 1 `trino-gateway` 扩展点、镜像构建与双模式配置

<a id="gateway-extension-points"></a>

### 1.1 `trino-gateway` 扩展点（高内聚、低耦合）

在 `trino-gateway` 代理内核中开放以下清晰扩展点，平台业务逻辑收拢在独立模块 `uqp-gateway-plugin`，做到代理内核与平台治理彻底解耦：

| 上游文件与位置 | 扩展点与作用 |
|---|---|
| [HaGatewayLauncher](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/ha/HaGatewayLauncher.java) | 配置了 `dataStore` 才调用 Flyway，在线网关可在没有配置库的情况下启动。 |
| [BaseApp](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/baseapp/BaseApp.java) | 省略 `dataStore` 时注入默认配置对象，关闭查询历史和数据库迁移。 |
| [HaGatewayProviderModule](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/ha/module/HaGatewayProviderModule.java) | 有配置库时绑定 JDBC 后端管理、查询历史和 OAuth 路由存储。无库时这三项使用空实现，仍绑定 `ActiveClusterMonitor`；生产在线模式的后端列表为空。仅显式配置客户端证书认证时才请求客户端证书。 |
| [ProxyServerModule](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/ProxyServerModule.java) | 以 Guice `OptionalBinder` 提供默认的 `ProxyRequestAuthenticator`，平台模块可绑定转发 JWT 签名器。 |
| [RoutingTargetHandler](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/ha/handler/RoutingTargetHandler.java) | `resolveRouting` 先调 `beforeRoute`，再应用头部覆盖与目标后端或路由组。UQP 分页找不到原后端时返回 404。 |
| `ProxyRequestHandler.java` | 流式转发后端响应，在提交、取页、心跳和取消阶段通知平台拦截器。历史记录按路由目标及网关模式处理。上游入口和平台实现分别维护其契约。[转发处理器](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/ProxyRequestHandler.java) |

网关内核通过 `ProxyRequestInterceptor` 调用平台插件。[接口定义](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/extension/ProxyRequestInterceptor.java) · [UQP 实现](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)

| 时机 | 契约 |
| --- | --- |
| 路由前 | `beforeRoute` 返回的 `InterceptResult` 可指定直达目标或路由组、要覆盖和要删除的请求头，以及缺失查询归属时是否返回 404。 |
| 决定是否记录查询历史 | `shouldRecordQueryHistory` 按路由目标判定。Adapter 从查询号定位原进程，Trino 使用已有路由记录。在线模式不写配置库。 |
| 提交取得后端响应 | `onQuerySubmitted` 接收 HTTP 状态、可选的查询号和可选的 `hasNextUri`。后者区分仍需翻页、终态和结果未知。 |
| 提交没有取得后端响应 | 每次已放行的提交只触发一次提交结果回调。无健康后端、签名或连接失败、超时等情形走 `onQuerySubmitFailed`，清理临时占位并记录拒绝原因。 |
| 取页、心跳与取消 | `onPaginationHeadPeek` 报告页状态。成功的 HEAD 心跳触发 `onQueryHeartbeat`。后端确认取消整个查询时才触发 `onQueryCanceled`。占位处理见 §2.6。 |

**构建与镜像**：同一份镜像包含扩展后的 `gateway-ha`、平台模块 `uqp-gateway-plugin.jar`（模块入口 `io.trino.gateway.uqp.UqpGatewayModule`，遵循 `BaseApp.java:74-84` 仅声明单个 `(HaGatewayConfiguration)` 构造器；所有平台 JAX-RS 资源类放在 `io.trino.gateway.uqp.*` 包下，避免触发 `ResourceSecurityDynamicFeature.java:51-55` 对非 `io.trino.gateway.*` 包强制追加 `ManagementAuthorizationFilter`）与 `jmx_prometheus_javaagent.jar`；启动按挂载的 `/etc/trino-gateway/config.yaml`（`uqp.mode: analytic` 或 `serving`）切换运行形态。

### 1.2 分析网关配置（`uqp-gateway`）

生产 Chart 将 `uqp-gateway-analytic-config` 的 `config.yaml` 挂载到 `/etc/trino-gateway/`。首次安装和升级均用同一份现场 `release.yaml` 渲染，完整配置见渲染出的 ConfigMap。[生产 Helm 发布](../uqp-platform/deploy/k8s-production/README.md#helm-发布) · [网关配置源文件](../uqp-platform/deploy/k8s-production/chart/files/core.yaml)

| 项目 | 生产 Helm 配置与行为 |
| --- | --- |
| 模式与配置库 | `uqp.mode=analytic`。PostgreSQL 的 JDBC 地址、用户和密码分别来自 `UQP_DB_URL`、`UQP_DB_USER`、`UQP_DB_PASSWORD`。网关启动时执行自身的 Flyway 迁移。 |
| 查询历史 | 启用 `dataStore.queryHistoryEnabled`，保留期配置为 8 小时，Console 每 5 分钟分批清理 7 小时 50 分钟前的记录（§6.1）。成功取得查询号的 Trino 提交会将提交体中的 SQL 写入 `query_history`；生产 Helm 未设置 `queryHistoryMaxQueryTextLength`，网关会保留完整文本。Adapter 查询由查询号定位实例。 |
| Trino 选路 | 默认路由组为 `_none`，未匹配和组不可用时的回退均关闭。`INFO_API` 每轮探测健康状态，间隔配置为 10 秒；组内选择见 §2.5。 |
| 配置与 Proxy 发现 | 配置快照刷新间隔为 10 秒，Adapter DNS 刷新间隔为 5 秒。 |

### 1.3 在线网关配置（`uqp-gateway-serving`）

同一网关镜像挂载 `uqp-gateway-serving-config`，以 `uqp.mode=serving` 启动。生产配置省略 `dataStore`，跳过 Flyway 和查询历史库。它只加载 `UqpGatewayModule`，集群探测模式为 `NOOP`，后端信息来自 Console 授权快照。[在线网关配置](../uqp-platform/deploy/k8s-production/chart/files/core.yaml)

| 项目 | 生产 Helm 配置与行为 |
| --- | --- |
| 授权快照 | 每 30 秒向 Console 的 `/internal/v1/serving/snapshot` 拉取一次，使用挂载的 `/etc/uqp/internal-api/token` 认证，缓存到 `/var/cache/uqp/serving-snapshot.json`。缓存卷及冷启动条件见 §2.7。 |
| Trino 协议 | 生产设置 `uqp.serving.trino-protocol.require-single-coordinator=true`。Adapter 查询通过查询号及 Headless 实例的 `/livez` 找到原进程。 |
| 自定义 JSON 接口 | `uqp.serving.http-api.enabled` 的代码默认值为 `false`，生产 Chart 沿用该值。 |

---

## 2 网关模块与双模式请求处理

分析入口依次定身份与租户、定数据源、解析 SQL 并判定表权限，再匹配资源组、选择目标与占位。在线入口直接使用授权快照。两个入口均剥离客户端伪造的转发身份，并以网关签名的短期 JWT 向后端传递已验证账号。

<a id="legacy-query-sequence"></a>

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
    alt Trino SQL
      GW->>GW: 用内置解析器识别表和操作
    else 其他引擎，解析缓存未命中
      GW->>EXT: 按引擎方言解析 SQL
    end
    opt 需要企业表权限判定
      GW->>EXT: 批量校验业务表读写权限
    end
    GW->>GW: 匹配租户、资源组、临时提额
    opt 查询需要占位
      GW->>RD: 检查并发与一天 / 七天用量
    end
  end
  rect rgb(245,255,248)
    Note over GW,BE: 签名转发
    GW->>BE: 清洗头部，注入平台标签、查询限额和转发 JWT
    BE-->>GW: 校验签名后返回 queryId 和初始页
    opt 已取得临时占位
      GW->>RD: 绑定正式 queryId，或在首批即终态时释放
    end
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
| 通用 | `GET /trino-gateway/livez`、`GET /trino-gateway/readyz`、`GET /uqp/readyz` | 免认证。生产 NetworkPolicy 按来源和 TCP 8443 放行，获准连接此端口的客户端也能访问探针。 | 网关存活、上游内核就绪、UQP 就绪（§2.8） |
| 通用 | `GET /v1/info` | 无 | 网关本地返回版本信息，无需连接后端 |
| 分析 | `POST /v1/statement` | token + 来源 + 表权限 + 并发/用量 | 经 `UqpProxyInterceptor` 治理后转发 |
| 分析 | `POST /uqp/v1/authorize` | 使用当前账号和原 SQL 检查目录、租户、资源组与表权限 | 仅返回授权结果、账号、租户和摘要，不提交 SQL，不占用槽位 |
| 分析 | `GET/HEAD/DELETE /v1/statement/...` | 分页 URI 中的随机串（Trino 协议） | 分别用于取页、心跳和取消，占位生命周期见 §2.6 |
| 分析 | `POST /uqp/v1/token`、`GET /uqp/v1/catalogs` | token + 来源 | 预登记人 token / 返回开放 `cid` 目录 |
| 分析 | `GET/POST /gateway/backend/*`、`GET /uqp/v1/usage`、`POST /uqp/v1/usage/reset`、`POST /uqp/v1/slots/release`、`POST /uqp/v1/queries/cancel` | token + 来源 + 仅 `svc_uqp_console` | 管理后端、查看与重置用量、释放占位、终止查询（§2.8） |
| 在线 | `POST /v1/statement` | `SERVING` JWT + 来源 + `cid` 白名单 + 只读检查 | 跳过表读权限、不调 SQL 解析服务，直转（§2.7） |
| 在线 | `GET/HEAD/DELETE /v1/statement/...` | 分页 URI 中的随机串（Trino 协议） | 取页、心跳和取消直转原后端 |
| 在线 | `POST /uqp/v1/query/sync`、`POST /uqp/v1/query/async`、`GET/DELETE /uqp/v1/query/async/{queryId}` | 仅 `uqp.serving.http-api.enabled=true` 时开放（默认关，回 `403 PATH_DENIED`）；`SERVING` JWT + 来源 + `cid` 白名单 + 只读检查，轮询与取消另验 `queryId` HMAC | 自定义同步/异步 JSON 接口（§2.7） |

模块内核心类（职责单一、内部保持清晰接口便于单测）：

| 组件 | 启用模式 | 职责 |
|---|---|---|
| `UqpForwardJwtSigner` | 两组 | 实现 `ProxyRequestAuthenticator`，用 `/etc/uqp/sign/<kid>.key` 为转发请求签发 5 分钟 RS256 转发 JWT（`sub` 为已验平台账号或翻页内部身份 `uqp-gateway`），并把 `X-Trino-User`、`X-Trino-Original-User` 统一写成该 `sub`、移除 `X-Trino-Original-Roles` |
| `UqpAuthService` | 两组 | 校验人 token（分析，对接 `TokenAuthenticator` SPI + `uqp_token_map` 12h 映射）或服务账号 JWT（本地 `console` 公钥验签）+ 来源网段 + 吊销 |
| `UqpAnalyticConfigStore` | 仅分析 | 在一个只读、可重复读事务内加载数据源、身份与吊销、租户、资源组、配额、Proxy 组、护栏和允许网段等配置。生产 Helm 刷新间隔为 10 秒，未配置时的代码默认值为 30 秒。 |
| `UqpServingSnapshotStore` | 仅在线 | 生产每 30 秒从 Console 拉取授权快照，使用 ETag，并将通过校验的响应写入本地缓存。Console 不可达时运行中的网关沿用已加载的快照。冷启动与缓存卷见 §2.7。 |
| `HeadlessAdapterDiscovery` | 两组 | 通过本入口已登记 Proxy 组的 Headless DNS 发现候选地址。`/readyz` 决定是否接新查询，`/livez` 暴露启动标识与组身份，用于定位已提交查询。排空进程可以继续提供已有页。 |
| `UqpProxyInterceptor` | 两组 | 实现 Fork 的 `ProxyRequestInterceptor`，编排分析/在线入口路由前治理、提交回调、4KB 流头窥探释放占位与取消回调 |
| `UqpServingQueryResource` | 仅在线 | JAX-RS 资源类，暴露 `/uqp/v1/query/sync` 与 `/uqp/v1/query/async/*` HTTP JSON 接口（默认关闭，§2.7） |

### 2.2 认证、来源检查与吊销

1. **提取凭据**：仅接受 `Authorization: Bearer <token>`；无头、非 Bearer 或 Basic Auth 一律回 `401 MISSING_TOKEN` 并带 `WWW-Authenticate: Bearer`。
2. **验签与身份识别**：
   - **服务账号 JWT**（三段式且 `iss=uqp-console`）：在本地 `/etc/uqp/console-keys/<kid>.pem` 校验 RS256 签名与 `exp`、`aud=uqp-gateway`；查本地快照确认账号 `status=ACTIVE` 且 `jti` 未吊销；分析模式要求 `workload ∈ {ETL, AGENT}`，在线模式要求 `workload == SERVING`，`console` 自己的 `svc_uqp_console`（`CONSOLE`）只能调管理接口（不符回 `403 WRONG_ENTRY`）。
   - **个人 token**（分析模式）：先查 Caffeine 缓存（上限 100,000，TTL 5 分钟），再按 token 的 SHA-256 查 PostgreSQL 的 `uqp_token_map`。首次验证调用企业 SSO 的 RFC 7662 Introspection（默认超时 3 秒），以数据库 UTC 时间写入 `first_verified_at`。有效期取平台 TTL（默认 12 小时）和 SSO 返回的到期时间中较早者。并发首次验证使用 `ON CONFLICT (token_hash) DO NOTHING`，随后读回同一条记录。若 `first_verified_at <= revoked_before`，返回 `401 REVOKED`。[个人 Token 验证](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java)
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
3. **解析业务表与写目标**。当前分析网关只执行 Trino SQL，使用 `TrinoSqlAnalyzer` 按会话目录、schema 和 SQL 摘要缓存语法分析结果。遍历查询作用域，排除 CTE 别名，补全表名，并检查写入目标。解析不完整时返回 `PARSE_INCOMPLETE`。Workspace 直连 Spark Connect 由 `SparkTableAccess` 识别受支持的 Spark 语法，对无法确认读写范围的语句拒绝执行。
4. **表权限判定**。Gateway 的 `AccessAuthorizer.authorizeTables` 和 Workspace 的 Spark 直连入口都调用 `uqp-authorization`。每张表按服务端映射的 `permissionName`、schema、表名及所需操作匹配当前账号的数据角色。Trino 信息架构和 JDBC 标准结构探测沿用原规则，`SHOW STATS` 需要来源表 READ。缺少授权返回 `TABLE_DENIED`，无有效授权依据且权限中心不可用时返回 `AUTHZ_UNAVAILABLE`。授权缓存有效期为 60 秒。

### 2.5 分析模式：资源组、选路与 Headless Adapter 发现

1. **定租户与资源组**：先定租户（§11.2），再只按本租户的分组规则定资源组（§3.1）。
2. **按数据源引擎选目标与组内调度策略**：
   - Trino：先取资源组的静态 `trino_group`（Trino 路由组，每个资源组都有，Trino 系统表探测也发往它），再经 `TrinoRoutingPolicyAdapter` 复用上游 `trino-gateway` 原生 `RoutingGroupSelector`（`FILE` MVEL 规则或 `EXTERNAL` 外部路由服务）；配置由配置库 `uqp_trino_routing_policy`（`mode` ∈ `{OFF, SHADOW, CANARY, ACTIVE}`、`canary_percent`、`external_url`、`timeout_ms`）热重载；调用前剥离客户端敏感头并注入验真上下文（`X-Uqp-Tenant`、`X-Uqp-Resource-Group`、`X-Uqp-Workload`、`X-Uqp-Vip-Tier`、`X-Uqp-Allowed-Routing-Groups`、`X-Uqp-Data-Source`），返回后强校验目标路由组必须位于租户允许清单、`X-Trino-Session` 仅允许收紧单查询上限、禁止注入 `uqp.*` 保留标签，超时或越界回退静态 Trino 路由组。OFF 沿用静态结果，SHADOW 异步记录策略与基线的差异，CANARY 对每次请求按配置百分比随机抽样，ACTIVE 对全部请求使用策略。配置库约每 10 秒刷新；静态模式已启用动态路由时，当前实现不会用数据库中的 OFF 覆盖它。[路由策略实现](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java)
   - Spark：取资源组的 `spark_pool`（Spark Engine）对应的 Spark Proxy（`uqp_adapter_group`）；分析入口直连 DB（MySQL / Doris / ClickHouse）：取数据源绑定的 `uqp_datasource.adapter_group_analytic`（分析入口 DB Proxy）。
   - **Trino 组内选后端**：生产启用 `QueryCountBasedRouterProvider`。配套的 `INFO_API` 只探测引擎健康，探测结果中的运行数和排队数均为零。两轮探测之间，每个网关 Pod 在组内选出后端后，将该后端的本地运行数加一。下轮探测会重置这些估算值，因此生产配置无法据此识别引擎的实际积压。[健康探测](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/ha/clustermonitor/ClusterStatsInfoApiMonitor.java) · [组内选择](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/ha/router/QueryCountBasedRouter.java)
   - **Proxy 组选实例**：`uqp_adapter_group.strategy` 支持 `ROUND_ROBIN`（默认）和 `RANDOM`。Console 保存策略后，网关在刷新配置和实例发现后使用新策略。
   - **Headless Adapter 实例发现（零 `console` 编排）**：`HeadlessAdapterDiscovery` 每 5 秒对已登记 `uqp_adapter_group` 的 `headless_service` 执行 DNS 解析（Headless Service 设置 `publishNotReadyAddresses: true`）。`/readyz` 决定可接新查询的实例，`/livez` 标识仍能取页的进程。按组的 `strategy` 选出目标 `http://<Pod IP>:<port>`；无健康实例直接回 `503`。
3. **并发占位与用量检查**：业务表查询和需要计算的无表查询（如函数调用或递归 CTE）均按 §3.3 占位。元数据操作免占位。简单字面量查询如 `SELECT 1` 通常免占位，Trino 或 Spark 租户的有效配额为零时仍检查占位。需要占位时，检查资源组按引擎并发与单账号并发、租户配额、Spark Engine 并发上限及 1 天/7 天用量。超限回 `429`（并发或配额满带 `Retry-After: 5`，用量超限写明恢复时刻）。启用过租户临时额外并发的租户和引擎无法确认占位时回 `503 TENANT_QUOTA_UNAVAILABLE`。其余租户启用生产副本确认时回 `503 QUOTA_UNAVAILABLE`，关闭确认时可降级放行。
4. **注入头与转发签名**：整行改写 `X-Trino-Client-Tags`（Trino 只读第一行）：剥离客户端自带的 `uqp.*` 标签，追加 `uqp.rg=<rg>,uqp.wl=<wl>,uqp.ds=<cid>`（租户 `vip_tier != NONE` 时附加 `uqp.vip=<P0|P1|P2>`，Spark 另附 `uqp.pool=<sparkPool>`）；写入单查询上限头与直连库保护规则会话设置，Trino 和 Spark 的运行时长上限先取该引擎的租户覆盖值，缺失时才取全局默认，再与资源组值取较小者；只设一项时采用该项，均未设置时 Spark 默认 3 小时，Trino 不注入运行时长上限；`UqpForwardJwtSigner` 签发转发 JWT。

`ResourceGroupMatcher` 按配置快照预建租户规则、时间窗、默认组与临时提额的索引。OFF 模式直接沿用静态路由，在线入口按授权快照复用单一 Trino 协调器的检查结果。

### 2.6 分析模式的分页转发与占位释放

- **提交响应**。网关解析初始 POST 响应取得查询号。分析网关收到 HTTP 200 和查询号时，已知终态就释放临时占位，否则将占位绑定到查询号，并发送提交审计。后端拒绝、缺少查询号或提交失败时，网关释放临时占位并记录拒绝。
- **分页寻址**。网关从分页 URI 提取查询号。Adapter 取页和取消回到创建查询的进程，见[查询归属](#proxy-page-ownership)。分析入口先从本地缓存找 Trino 的原后端，再查配置库 `query_history`。查询号无记录返回 404，查库失败返回 `503 QUERY_LOOKUP_FAILED`。生产在线入口使用快照中的唯一 Trino 协调器地址跨网关副本取页。
- **转发响应**。取页 GET 在虚拟线程上读取后端响应。网关读取最多 4 KiB 的前缀，只对 HTTP 200 页扫描顶层 JSON 字段。小页可直接返回；大页先发出已读前缀，后续以 32 KiB 块拷贝。生产 `proxyResponseConfiguration.responseSize` 为 16 MB，已知长度超限时在响应前返回 502；传输中才发现超限时中断响应。[分页转发](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/ProxyRequestHandler.java)
- **终态与续租**。按 Trino 协议页的字段顺序，非空 `nextUri` 表示仍有下一页，分析网关按 55 秒节流续租。空 `nextUri`、JSON 对象结束，或先到达 `columns`、`data`、`stats`、`error` 时判定终态并释放占位。前缀不足以判定，或后端返回 404/410 时，此次取页既不释放也不续租。后续终态、完成事件或占位过期可收回占位。[前缀判定](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/extension/TrinoPaginationHeadPeeker.java)
- **心跳与取消**。后端对 HEAD 心跳返回 200 时，分析网关按相同策略续租。整条查询的取消获得后端 2xx 确认时释放占位。

#### 转发热路径的缓存

| 阶段 | 热路径机制 |
| --- | --- |
| **认证与网段** | 网关按 `kid` 预建 `JWTVerifier` 并缓存已验签服务账号 JWT（命中仍实时检查过期、公钥轮换、快照吊销与网段）；Proxy 组（`GatewayKeyStore`）同步缓存转发 JWT 验签结果；`CidrMatcher` 缓存不可变字节掩码。 |
| **请求体与响应** | `MultiReadHttpServletRequest` 直接复用已解码 SQL 字符串；`ProxyUtils` 未开启请求分析器时跳过重读与小写扫描；提交响应 JSON 单次解析并共享 `queryId`。 |
| **SQL 解析** | 非 Trino 查询经词法预检完全跳过 Trino ANTLR4；Trino（分析/在线双入口）与外置解析器均内置 100,000 条有界解析缓存并复用单次 `SHA-256`；在线入口词法守卫单遍折叠空白并在 `SELECT` 时跳过 `topLevelWords`。 |
| **路由与匹配** | `ResourceGroupMatcher` 按快照引用预索引租户规则（含预解析时间窗）、默认组与临时提额；动态 Trino 路由在 `OFF` 时零拷贝短路；在线入口按快照引用缓存单 Trino 协调器检查。 |
| **翻页与透传** | 分页路径经单遍扫描校验并提取 `queryId`，使用固定大小的缓冲区转发页，并按查询号对续租节流。 |

<a id="serving-readonly"></a>

### 2.7 在线模式的只读查询与快照

生产 Helm 默认部署在线网关和在线 DB Proxy，各 2 个副本。业务接入时还需给在线服务账号单独授权数据源。[生产副本配置](../uqp-platform/deploy/k8s-production/chart/values.yaml)

在线网关默认服务标准 Trino 协议。提交时用本地授权快照校验 `SERVING` 账号、吊销状态、来源网段和账号获准的 `cid`。标准协议从 `X-Uqp-Data-Source` 或 `c<cid>` 形式的 catalog 识别数据源。在线请求不占分析配额，也不调用配置库、HR、表权限或外部 SQL 解析服务。

所有引擎先通过词法只读检查。Trino 还使用内置解析器验证整条 SQL 只读，并校验非 `system` catalog 属于获准数据源。生产要求对在线标准协议开放的 Trino 数据源指向同一协调器地址；配置多个不同地址时，Trino 提交会被拒绝。直连库使用在线 DB Proxy 和在线只读凭据。运行时长、结果行数、字节数及实例并发限制按引擎和护栏配置下发。[在线准入](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/ServingAdmission.java) · [标准协议入口](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)

#### 可选 JSON 接口

`uqp.serving.http-api.enabled` 默认关闭，访问返回 `403 PATH_DENIED`。启用后，同步与异步提交均根据快照的 `cid` 选择指定的 Trino 后端或健康的在线 Adapter，生产基础 Chart 的在线 Proxy 是 DB Proxy。请求可设置 `timeoutSec` 来收紧护栏超时。DB Proxy 支持 `params` 绑定，例如 `{"cid":"48","sql":"SELECT shop_id FROM daily_sales WHERE dt = ?","params":["2026-11-30"],"timeoutSec":5}`。对 Trino 后端，网关原样提交 SQL，并将 `params` 放在平台专用请求头中，当前实现不会将占位符改写为 Trino 的参数化语句。[JSON 提交实现](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/UqpServingQueryResource.java)

| 调用 | 客户端行为与返回值 |
| --- | --- |
| `POST /uqp/v1/query/sync` | 网关取完各页后返回 `state=FINISHED`、`queryId`、`cid`、`columns`、`rows`、`rowCount` 和 `elapsedMs`。Adapter 提交携带 200 ms 快返窗口。同步并发已满返回 429，结果超过同步上限返回 422，轮询超时返回 504。 |
| `POST /uqp/v1/query/async` | 响应包含签名查询号、首批列和行、行数及状态。首批即为最后一页时直接返回 `FINISHED` 或 `FAILED`。仍有下一页时返回 `RUNNING` 和 `nextCursor`。 |
| `GET /uqp/v1/query/async/{queryId}?cursor=...` | 使用同一服务账号，把上一响应的 `nextCursor` 传为 `cursor`。每页可能含结果行；当状态为 `FINISHED` 或 `FAILED` 时结束。 |
| `DELETE /uqp/v1/query/async/{queryId}?cursor=...` | 使用同一服务账号及最近一次返回的 `nextCursor`。缺少或无效的游标返回 `400 INVALID_CURSOR`。后端确认取消后返回 `state=CANCELED`。 |

签名查询号绑定服务账号、后端标识与后端查询号，游标绑定该签名查询号和分页位置。网关副本共享相同的 HMAC 密钥时均可处理取页与取消。

#### 快照与冷启动

生产 Chart 将快照地址渲染为 `https://uqp-console.<命名空间>.svc:8443/internal/v1/serving/snapshot`。在线网关携自身的内部令牌每 30 秒拉取，使用 ETag 处理 304。Console 不可达时，运行中的网关继续使用已加载的授权，这期间 Console 上新发生的吊销和授权变更要等刷新成功才生效。

启动时先读 `/var/cache/uqp/serving-snapshot.json`，读不到有效缓存才尝试已配置的种子文件。生产默认每 Pod 使用 64 MiB `emptyDir`，同一个 Pod 内容器重启可以复用缓存；新建 Pod 默认要等 Console 返回有效快照。现场可用 `servingSnapshotCache` 配置已有或新建 PVC，在卷内已有有效缓存时支持跨 Pod 重建恢复。`uqp.serving.snapshot-source=file` 从配置的种子文件周期性重载。[生产缓存配置](../uqp-platform/deploy/k8s-production/chart/values.yaml) · [快照加载与刷新](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/config/UqpServingSnapshotStore.java)

### 2.8 管理接口、就绪检查与 `uqp.*` 配置项

- **就绪检查 `GET /uqp/readyz`**：
  - 两种模式都要求网关已加载 Console 验签公钥，且转发 JWT 签名器就绪。分析入口还要求已成功加载配置，在线入口要求已接受有效快照。三项条件满足时返回 200，否则返回 503。
  - 探针读取进程内状态。配置库中断后，持有上一版配置的分析网关仍可就绪。在线响应给出快照版本、来源和年龄。Redis 写入和 Adapter 分页需用真实请求验收。[就绪判断](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpHealthResource.java#L63)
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

网关公开四个可替换的企业接口。分组规则、并发控制、来源网段匹配和 Proxy 实例发现由平台模块实现。[企业 SPI 声明](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)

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

每段 Lua 只操作一个槽位。占位、绑定和释放分别按以下顺序处理跨槽位写入。

1. **占位（分析查询提交前）**。业务表查询和无表计算（如 `SELECT * FROM UNNEST(ARRAY[1,2])`、函数调用、递归 CTE）都要占位。网关识别的元数据操作和表结构探测免占位。简单字面量查询（如 `SELECT 1`）通常免占位，但 Trino、Spark 租户基础配额为 0 时仍须检查并会被拒绝。完成事件的用量计量另按 §3.4 处理。[网关占位判定](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L904)
   - `{rg}` 脚本清理过期成员，按当前引擎（`trino` / `spark` / `db`）检查资源组并发、账号并发以及 1 天/7 天组级与账号级用量（读 7 个日键），都通过就把 `pendingId` 加进当前引擎对应的两个 ZSET（`uqp:conc:rg_z:{rg}:<engine>` 与 `uqp:conc:acct_z:{rg}:<engine>:<acct>`）；
   - Trino、Spark 查询在 `{tenant}` 脚本中优先占共享名额，基础容量取 `uqp_tenant.trino_quota` 或 `spark_quota`。基础容量大于零且全租户共享临时额外并发有效时，共享上限为基础容量加临时增加数。到期立即恢复基础上限，既有查询继续按原租期执行。共享已满时，只有匹配租户、引擎、账号且尚未过期的专属授权可以使用额外名额。租户基础配额为 0 时拒绝。占位记录保存类别，Gateway 和 Meter 据此操作原有名额，授权到期后仍可续租或释放已有占位。
   - Spark 查询最后跑 `{pool}` 脚本，检查 Spark Engine 总并发并登记；
   - 都通过后写 `uqp:slot:p:{pendingId}`（含 `rgEngine`）。启用生产副本确认时，网关在同一条 Redis 连接上执行 `WAIT`，至少一个副本确认写入才放行；未确认则尝试清理本次占位，返回 HTTP `503`。[占位与副本确认](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java#L601)
   - 超限返回 `CONCURRENCY_GROUP`、`CONCURRENCY_ACCOUNT`、`TENANT_QUOTA_FULL`、`POOL_FULL`，或 `CPU_1D`、`CPU_7D`、`ACCOUNT_CPU_1D`、`ACCOUNT_CPU_7D`、`SPARK_1D`、`SPARK_7D`、`ACCOUNT_SPARK_1D`、`ACCOUNT_SPARK_7D`；网关回 `429`，原因用中文写明哪一项满了、当前数和上限，`TENANT_QUOTA_FULL` 还写明租户和引擎。
2. **绑定（`onQuerySubmitted`）**。首个响应已是终态时，网关直接释放临时占位。查询还在运行时，网关先写查询记录，再把各并发集合里的 `pendingId` 换成 `queryId`，租期为 360 秒。若 Redis 切主导致绑定报错，原网关在 60 秒临时租约内后台补绑，无需客户端再翻页。补绑时若 Redis 已有结束标记，网关会清理占位。临时租约到期后不再补建。[提交回调](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L267) · [绑定实现](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java#L662)
3. **续占位（翻页非终态）**：每个查询最多每 55 秒一次，刷新占位记录的过期时间和各 ZSET 的分值，不碰用量。
4. **释放（终态、取消、转发失败、平台管理员手动释放）**：读占位记录，从记录指向的各 ZSET 删除成员并删记录，幂等。手动释放只清计数，不停查询。
5. **记用量（`uqp-usage-meter`）**：
   - 先写已结束标记，挡住迟到的绑定。同一脚本读取已有占位记录并标为 `releasing=1`，保留各集合的信息供失败重试；
   - 按记录释放它指向的 `{tenant}`、`{pool}` 集合，记录里的资源组或账号与事件不同时，也释放记录那一组的 `{rg}` 集合；
   - 再用一段 `{rg}` 脚本释放事件里资源组和账号的集合，并按 `queryId` 只记一次用量：去重键 `uqp:metered:{rg}:<queryId>` 不存在才写入，并按完成日 `INCRBY` 组级、`HINCRBY` 账号级用量；
   - 若占位记录缺失或没有池名，按事件中的 `sparkPool` 释放池集合。最后删除标为 `releasing=1` 的占位记录并刷新已结束标记。[Meter 清理与入账](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java#L189)
   - 以上处理仅针对用量窗口内的事件。完成日早于今天及前六个自然日的事件跳过，未来日期按今天计。[完成日归属](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java#L256)
6. **清零（`console`）**：按整组或单账号清当天或近 7 天的用量，返回清掉的毫秒数，`console` 记入 `uqp_usage_reset_log`。

### 3.4 `uqp-usage-meter` 轻量消费者设计

- **形态**：无状态 Java 服务（部署见 §8.2），消费者组 `uqp-usage-meter` 同时订阅 `uqp-audit-trino` 与 `uqp-audit-adapter`。
- **提取规则**：
  - Trino 事件：解析 `eventPayload.metadata.queryId`、`context.user`、`context.clientTags`（`uqp.rg=`、`uqp.wl=` 各取最后一个，网关的标签追加在客户端标签之后），用量取 `statistics.cpuTime`（转毫秒），`meter = "cpu"`。资源组标签为空或工作负载为 `SERVING` 的事件跳过。分析入口转发的探测查询同样带资源组标签，满足计量条件时按实际 CPU 用量入账。[网关标签](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L852) · [计量事件筛选](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/MeterEvent.java#L85)
  - Adapter 事件：解析 `queryId`、`account`、`resourceGroup`、`sparkPool`、`engine`、`usage`、`usageMs`；`resourceGroup` 为空或 `usage=serving` 的跳过；`engine == SPARK` 时 `meter = "spark"`，其余 `db-adapter` 记录只兜底释放占位、不计用量。
- **可靠性**。Meter 按分区顺序处理记录，批末一次提交各分区已连续处理到的下一位点。启用生产副本确认时，每条需写 Redis 的记录（含重复投递）都在写入的同一连接上执行 `WAIT 1 1000`。副本未确认或 Redis 短暂不可用，当前记录及本批尚未处理的记录回退重试，已处理的前缀仍可提交。非分析、超出窗口、解析失败（`parse_error`）和不可重试的 Redis 数据错误（`redis_error`）均跳过并推进位点。位点提交失败可能重投，正用量按资源组和查询号去重。[Kafka 批次、回退和提交](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/MeterLoop.java#L178) · [逐条副本确认](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java#L172)
- **存活检查**：`/livez` 在消费循环已停或 120 秒没拉取时回 503；消费循环出错时进程退出，由 K8s 重启。

---

## 4 错误码、审计与 Kafka

### 4.1 统一错误码

- **分析模式（Trino 协议）**。认证、来源或管理鉴权失败回 HTTP `401` 或 `403`。资源组、账号、租户或 Spark Engine 并发满，以及 Adapter 数据源并发或结果缓存已满（`ADAPTER_FULL`），回 `429` 并带 `Retry-After: 5`。累计用量超限也回 `429`，省略该响应头（见 §3.3）。依赖不可用回 `503`，取页查不到回 `404`，页已过期或 Adapter 进程已更换可回 `410`。表权限、只读策略或 SQL 解析等业务拒绝使用 HTTP `200` 的 Trino `QueryError`，明细码包括 `TABLE_DENIED`、`READ_ONLY_MODE` 和 `PARSE_INCOMPLETE`。[网关限额响应](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L1015) · [Adapter 满载响应](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/AdapterServer.java#L542)
- **在线模式**。走 Trino 协议时同样透传 Adapter 的 HTTP 状态和 `Retry-After`。在线 Adapter 满载回 `429 ADAPTER_FULL`，重试间隔为 1 秒。默认关闭的 JSON 接口（§2.7）使用以下状态码，响应体含 `code`、`message`，查询号已知时可带 `queryId`。[网关转发响应](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/ProxyRequestHandler.java#L733)
  - `401`（`MISSING_TOKEN` / `BAD_TOKEN` / `TOKEN_EXPIRED` / `REVOKED`）
  - `403`（`WRONG_ENTRY` / `SOURCE_NOT_ALLOWED` / `DATASOURCE_DENIED` / `PATH_DENIED`）
  - `400`（`READ_ONLY_MODE` / `INVALID_CID` / `INVALID_QUERY_ID` / `SQL_SYNTAX_ERROR`）
  - `404`（`QUERY_NOT_FOUND`）
  - `429`（`ADAPTER_FULL`，带 `Retry-After: 1`）
  - `504`（`QUERY_TIMEOUT`）/ `503`（`BACKEND_UNAVAILABLE`）/ `422`（`EXCEEDED_RESULT_LIMIT`）

### 4.2 提交记录与拒绝记录（`uqp-audit-gateway`）

每条记录为 UTF-8 JSON。提交记录的 Kafka key 是 `queryId`，拒绝和受信访问记录使用空 key。

- **公共字段**含 `recordType`（`SUBMITTED`、`REJECTED`、`TRUSTED_ACCESS`）、`recordId`（UUID）、`recordTime`（Unix 毫秒）、`entry`、`gatewayInstance`、`method` 和 `path`。身份、租户及请求上下文随入口和处理阶段填充。认证失败时可只有客户端 IP、拒绝阶段、原因和 HTTP 状态等信息。[认证失败记录](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java#L336) · [受信访问记录](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java#L743)
- **`SUBMITTED`** 含 `queryId`、`cid`、`engine`、`forwardGroup`、`backend`、`limits`、提交的 `sql` 及其 SHA-256 `sqlHash`。分析入口还记录 `catalog`、`schema`、`statementType`、`resourceGroup`、`ruleId`、`sparkPool` 和表授权明细 `tables`（含 `name`、`access`、`grantedBy`）。在线入口的 `tables` 为空数组。[分析入口字段](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L953) · [在线 JSON 入口字段](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/UqpServingQueryResource.java#L620)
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

驱动声明自身类型，接收查询请求与连接配置，把列、行、终态及可用的原生指标交给结果接收器。通用外壳按查询号取消引擎工作并回收资源。[驱动声明与流式回调](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/QueryEngineDriver.java)

- 通用外壳基于 Javalin（Jetty）提供 HTTP 服务，负责转发 JWT 验签、查询提交/翻页/心跳/取消、小结果快返、护库限制、每实例并发控制、优雅排空和完成审计。Adapter 按编码后的行数据及分隔符估算页大小，目标为 1 MiB。单行超过目标时整行单独返回。列定义、统计等协议字段另计，因此 HTTP 响应可能超过 1 MiB。[分页与行缓冲实现](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/QuerySession.java)
- 新增引擎类型只需实现 `QueryEngineDriver`，零改动通用协议与治理代码。

<a id="52-trino-协议查询号编码与-k8s-statefulset-寻址"></a>

<a id="proxy-page-ownership"></a>

### 5.2 Trino 协议、查询号与 Adapter 归属

- 新 ID 为 `yyyyMMdd_HHmmss_nnnnn_uqpa<boot32hex><nonce32hex>z<groupSlug>z`。两段 32 位十六进制数分别标识进程本次启动和单次查询。`groupSlug` 须匹配已为当前入口登记的组。客户端原样使用响应中的 `nextUri` 及其随机令牌。
- Adapter 签发查询号时直接将当前进程启动标识 `bootId`（128 位随机 hex）与 `groupSlug` 编入 `queryId`，不依赖 Redis。分析网关与在线网关凭 `queryId` 内的 `bootId` 与 `groupSlug`，从当前入口已登记 Proxy 组的 Headless DNS 和实例 `/livez` 确认 `bootId`、组、用途与引擎类型，无需任何外部状态存储。`/readyz` 用于选接新查询的进程，排空中的实例仍可供原查询取页。每次取页仍由对应 Adapter 校验随机令牌，取消也发往原进程。
- 如果实例目录暂时不可用，或该 `bootId` 从未被本网关观测到且仍处于 8 秒 DNS 传播宽限期内（覆盖 JVM 3 秒 DNS 缓存与 CoreDNS 同步窗口，避免 `maxSurge` 新 Pod 误判），返回 `503 ADAPTER_OWNER_UNAVAILABLE`，客户端可重试相同取页请求。超过宽限期或已观测过的 `bootId` 在完整扫描后确认消失，返回 `410 ADAPTER_OWNER_GONE`。同一进程上的会话已过期或取页令牌有误可返回 `404 QUERY_NOT_FOUND`。JDBC 连接和结果集、Spark Connect 结果迭代器、已缓冲的行及末页都不能跨 Adapter 进程恢复。平台不自动重跑 SQL，调用方决定何时安全地重新提交。
- **历史 ID 和迁移。** 旧版 StatefulSet 使用 `yyyyMMdd_HHmmss_nnnnn_<groupSlug>x<ordinal>`；新版 Adapter 一律签发上述 `uqpa<boot32hex><nonce32hex>z<groupSlug>z` 格式，不再需要 `UQP_REDIS_URI`。新版网关仍兼容按登记的组和 StatefulSet 序号取旧查询页。切换控制器前先暂停新提交并排空旧执行进程，新版分析/在线网关及三个 Proxy 组（Adapter）就绪后再开流量。回退至旧版前，同样先排空新版 Adapter 查询。[迁移与回退](../uqp-platform/deploy/k8s-production/README.md#adapter-迁移)
- Adapter 使用 Trino 的 `QueryResults` 序列化结果页。有后续页时，`nextUri` 排在 `columns` 和 `data` 前。分析网关只读 HTTP 200 翻页响应的前 4 KiB 来判断终态。找到有效的 `nextUri` 就续租，确认终态才释放。前缀不足以判定或状态码非 200 时保留现有占位，后续可由终态回调、Meter 完成事件或租期届满回收。[结果页序列化测试](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/test/java/io/uqp/adapter/AdapterServerTest.java#L207) · [流头判断](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/extension/TrinoPaginationHeadPeeker.java#L40) · [占位回调](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L300)

### 5.3 转发 JWT 验签、护库限制、小结果直返与排空

- **转发 JWT 验签**：读取 `/etc/uqp/gateway-keys/<kid>.pem`（热重读目录约 1 分钟）验签 RS256 转发 JWT（5 分钟有效），拒绝未带或伪造转发签名的直连请求（401）。
- **并发与护库限制**：从网关带来的 `X-Trino-Session` 读取 `uqp_max_concurrency_per_instance`、`query_max_run_time`、`uqp_max_result_rows`、`uqp_max_result_bytes`、`uqp_sync_wait_ms`；
  - 请求没带的上限取默认值：`db-adapter` 运行时长 60 秒、50,000 行、50MiB；`spark-adapter` 运行时长 3 小时，不设行数和字节上限（Spark 只限运行时长）；
  - 并发满等待上限：分析入口 Proxy 组 ≤ 5 秒、在线入口 DB Proxy ≤ 0.1 秒，仍满立即回 `429 ADAPTER_FULL`（带 `Retry-After`）；
  - 结果行数或编码字节超直连库保护上限：立刻 `cancel()` 底层执行并回 `EXCEEDED_RESULT_LIMIT`（提示加 `LIMIT`，不静默截断）；
  - 5 分钟无翻页且无心跳自动取消并标 `ABANDONED_QUERY`。
- **小结果一次直返**：提交后最多等待 `uqp_sync_wait_ms`（默认及上限均为 200 毫秒）。组装首页时，如果查询已经成功完成且全部结果行都装进首页，初始 `POST` 响应直接返回列与行并结束查询。查询仍在执行或还有行待取时，客户端按 `nextUri` 继续。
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
  - Console 暂时不可达时，已运行的 Proxy 保留上次成功取得的连接信息。原凭据仍在数据库有效时，可继续使用。首次访问的 `cid` 或重建后的 Pod 需要重新从 Console 获取凭据。刷新时服务端确认凭据已撤销，会清除对应缓存。[凭据获取和刷新](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/ConnectionCache.java#L161)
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
  - `uqp_datasource_secret` 存放整份连接凭据（`jdbcUrl`、账号、密码）经 AES-256-GCM 加密的 `ciphertext`、主密钥版本 `key_version` 和每次凭据变更递增的 `secret_version`。Helm 将 Secret `uqp-console-master-key` 挂载到 Console 的 `/etc/uqp/master-key/`。Console 从 `v<N>.key` 读取 Base64 编码的密钥，从 `active-version` 读取写入版本（文件缺省时用 1）。现场由企业 KMS 管理密钥时，需由部署方将密钥按此格式提供给 Console。两个网关均不读凭据表。同一 `cid` 按 `usage` 分别配置分析账号和在线只读账号，缺少 `serving` 凭据时在线查询无法连接。[主密钥读取与解密](../uqp-platform/uqp-console/src/main/java/io/uqp/console/SecretCrypto.java)
- **两个内部只读接口**（HTTPS 8443，证书 Secret `uqp-console-tls`）：每个调用方一个静态内部令牌，放在 Secret `uqp-internal-tokens`，`serving` 给在线网关（`uqp-gateway-serving`）、`adapter` 给 DB Proxy（`uqp-db-adapter`），各自只能调自己的接口，打不开管理接口；`console` 每 10 秒重读令牌文件，换令牌不用重启。
  1. **给 `uqp-gateway-serving`**：`GET /internal/v1/serving/snapshot`（支持 `ETag / If-None-Match`，仅返回非敏感数据）：
     ```json
     {
       "version": "live-6c5aef791a539f23",
       "allowedNetworks": ["10.20.0.0/16"],
       "serviceAccounts": {"svc_web_portal": {"status": "ACTIVE", "workload": "SERVING", "tenant": "public"}},
       "revokedJtis": [],
       "adapterGroups": {
         "db-serving-g1": {
           "name": "db-serving-g1", "groupSlug": "dbsg1", "kind": "DB", "entry": "serving",
           "sparkPool": null, "statefulSet": "uqp-db-adapter-serving",
           "headlessService": "uqp-db-adapter-serving.uqp.svc.cluster.local", "port": 8080, "strategy": "ROUND_ROBIN"
         }
       },
       "trinoBackends": {},
       "datasources": {"48": {"engine": "MYSQL", "adapterGroup": "db-serving-g1", "trinoCluster": null}},
       "servingGrants": {"svc_web_portal": ["48"]},
       "guardRules": {"*": {"maxRunTimeSec": 5, "maxRows": 10000, "maxBytes": 16777216, "maxConcurrencyPerInstance": 20}},
       "dedicatedGateways": {}
     }
     ```
     示例中，租户 `public` 的在线账号 `svc_web_portal` 可经 `db-serving-g1` 访问 MySQL 数据源 `48`，使用 `*` 的兜底护库规则。Console 按内容生成 `version`。网关允许省略 `dedicatedGateways`，其余顶层字段均必需，即使内容为空也须保留对应数组或对象。组的 `groupSlug` 须为唯一的小写字母或数字串。在线数据源引用无效组或组类型与引擎不匹配时，网关跳过该数据源。[Console 快照组装](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ServingSnapshot.java) · [在线网关校验](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/config/ServingSnapshotParser.java)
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

生产配置库为 PostgreSQL。Console 启动时按 Flyway 版本顺序迁移，使用 `uqp_schema_history` 记录版本。同库的网关内核有独立的迁移历史。[Console 迁移入口](../uqp-platform/uqp-console/src/main/java/io/uqp/console/SchemaMigration.java) · [全部生产迁移](../uqp-platform/uqp-console/src/main/resources/db/migration) · [网关内核迁移](../uqp-platform/trino-gateway/gateway-ha/src/main/resources/postgresql)

| 设计对象 | 真实表结构与变更 |
| --- | --- |
| 数据源、双用途凭据、在线授权、Proxy 组 | `uqp_datasource.cid` 为 `VARCHAR(64)`，`catalogs_json` 为可空的 `TEXT`。凭据以 `(cid, usage_type)` 唯一标识，`ciphertext` 使用 PostgreSQL `BYTEA`。在线授权按 `(account, cid)` 保存。[基础表](../uqp-platform/uqp-console/src/main/resources/db/migration/V1__console_tables.sql) |
| 数据源租户授权、Trino 路由策略、资源申请与交付 | V5 建立治理与审批表，V6 增加待交付状态和交付记录。[治理与审批](../uqp-platform/uqp-console/src/main/resources/db/migration/V5__governance_routing_and_approvals.sql) · [交付跟踪](../uqp-platform/uqp-console/src/main/resources/db/migration/V6__approval_delivery_tracking.sql) |
| 租户、引擎配额、专属网关 | 租户归属、管理员和允许清单见 §11.1。V3/V4 定义租户临时额外并发，V7 定义租户查询护栏，V8 拆分按引擎的资源组并发，V9 登记租户专属入口。[租户护栏](../uqp-platform/uqp-console/src/main/resources/db/migration/V7__tenant_query_guards.sql) · [按引擎配额](../uqp-platform/uqp-console/src/main/resources/db/migration/V8__per_engine_rg_concurrency.sql) · [专属入口](../uqp-platform/uqp-console/src/main/resources/db/migration/V9__tenant_dedicated_gateways.sql) |

---

## 7 轻量 SQL 解析服务（`uqp-sql-parser`）

职责高度收敛：**仅服务分析网关（`uqp-gateway`）的非 Trino SQL，只做表提取 + 读写类型判定 + 语法安全拦截**（在线网关 `uqp-gateway-serving` 不调本服务，Trino SQL 由网关内置解析器处理）：
- **进程**：Python 3.12 + 锁定版本 `sqlglot`，gunicorn `sync` worker（数 = CPU limit，CPU request 与 limit 相同，免得限流把正常语句拖成超时；`max_requests=10000`），监听 8090（仅 ClusterIP 内网）；
- **单接口 `POST /v1/analyze`**：
  - 请求：`{"dialect":"spark|mysql|clickhouse|doris","sql":"...","defaultSchema":"sales"}`
  - 解析服务限制 SQL 最多 524,288 个 Unicode 码点（Python `len(sql)`）、AST 最多 10,000 个节点。单条 CPU 时间预算为 `0.4 秒 + 0.002 秒 × 码点数 / 1024`。完整 JSON 请求体另按字节计，上限为 2,162,688 字节（2 MiB + 64 KiB）。[解析服务限制与计时](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-sql-parser/app.py)
  - 规则：多语句 → `MULTI_STATEMENT`；表带 catalog 三段前缀 → `CATALOG_PREFIX`；不完整或未知写/DDL/CALL/表函数 → `PARSE_INCOMPLETE` / `UNSUPPORTED_STATEMENT`（`errorMessage` 用中文写明原因）；
  - 状态码：解析超时回 `503`（`PARSE_TIMEOUT`，可重试）；方言不支持回 `400`；请求体超限回 `413`；其余结果都回 `200`，看 `ok`；
  - 成功响应：`{"ok":true,"statementType":"SELECT|INSERT|...","readOnly":true,"tables":[{"schema":"sales","table":"orders","access":"READ"}]}`。

> 注：基于数据平台审计湖表的离线 SQL 模板统计、慢查询分析等非在线衍生能力不影响运行链路，留作后续独立补充，不纳入本期部署与设计范围。

---

## 8 部署、网络与简化证书轮换

### 8.1 双模式网关 Deployment、资源基线与网络隔离

分析和在线网关使用同一镜像，生产 Chart 为两者开启 HTTPS 8443，关闭 HTTP 监听，指标走 HTTP 9404。证书由现场 Secret 提供。证书算法、有效期和跨集群中转的双向认证由现场配置决定。[网关清单](../uqp-platform/deploy/k8s-production/chart/files/core.yaml)

两个网关各默认 2 副本，由 Helm values 指定副本数。滚动更新设置 `maxUnavailable: 0` 和 25 秒 `preStop`。副本数至少为 2 时，PDB 允许自愿驱逐 1 个 Pod；需要按 CPU 自动扩容的环境须另配 HPA。JVM 参数与请求、限制可随 release 调整。[资源与 JVM 默认值](../uqp-platform/deploy/k8s-production/README.md#默认容器规格与-jvm-参数) · [Chart values](../uqp-platform/deploy/k8s-production/chart/values.yaml)

两个网关都暴露 ClusterIP。分析入口允许同命名空间的 Console 和带分析入口标签的命名空间，在线入口按在线入口标签放行，监控使用独立规则。需要跨集群时，两个中转层间的 mTLS、对端身份验证和远端入口由现场交付。下游 Trino 的地址来自登记配置，引擎端入站规则由提供方落实。[网络放行](../uqp-platform/deploy/k8s-production/README.md#网络与缓存)

### 8.2 Adapter、`uqp-usage-meter`、`uqp-sql-parser` 与 `uqp-console`

三组 Proxy 通过 Headless Service 发现实例，`8080` 提供查询和就绪检查，`8090` 提供指标。DB Proxy 与 Spark Proxy 的终止宽限期分别为 180、1860 秒。维护时需核对原实例的执行中查询与缓存页；删除持有游标的进程会使后续取页失败。[副本与维护](../uqp-platform/deploy/k8s-production/README.md#副本与维护)

Meter 在 `8081` 提供探针和指标。Parser 在 `8090` 接收 `POST /v1/analyze` 和健康检查，访问 `/metrics` 返回 404。Console 的管理页面、内部接口及指标使用 HTTPS 8443。各组件资源规格统一见[生产手册](../uqp-platform/deploy/k8s-production/README.md#默认容器规格与-jvm-参数)，Parser 路径见[WSGI 入口](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-sql-parser/app.py)。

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
- Console 在登记 Trino Engine 时向登记的协调器 URL 请求 `GET /v1/info`，读取 `environment`。现场网络需放通该 URL 的实际端口。重复的 `environment` 会阻止登记。[协调器探测](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoInfoClient.java#L34)
- 内存写绝对值（`memory_mb`），因为 Trino 484 改百分比不会对在用的组即时生效。
- 表由 Trino 首次启动时自己建好，`console` 只写行：持 PostgreSQL 咨询锁在一个事务里写，新 Trino Engine 的原生资源组和选择器一起插入，之后按（`environment`、父组、组名）原地更新；`environment`、`scheduling_policy`、`scheduling_weight` 一律显式写。
- Console 在写入前校验整棵资源组树，启动时还会尝试同步已有配置。现场可核对 Console 与引擎资源组库的同步状态，排查树尚未写入、内容不一致或资源组库不可读。[同步与写入实现](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstopWriter.java)

<a id="certificate-rotation"></a>

### 8.4 密钥与证书轮换

<a id="key-rotation"></a>

网关从 `uqp-gateway-tls` 读取服务端 PEM，Console 从 `uqp-console-tls` 读取证书与私钥。生产 Chart 引用现场准备的 Secret。上游 JWT 签名密钥、Console 凭据加密主密钥和服务端 TLS 证书分别轮换。部署步骤及保留旧版本的窗口见[生产手册](../uqp-platform/deploy/k8s-production/README.md#密钥轮换扩缩容与回滚)；客户端的私有 CA 见 [CLI 信任配置](#cli-trust)。

启用在线 JSON 异步接口时，各在线网关实例需要相同的查询句柄 HMAC 密钥。服务启动时从文件读取一把密钥，签发和校验都使用该值。换钥前先排空在途异步句柄；混用新旧密钥的副本会拒绝彼此签发的句柄。标准 Trino 协议分页使用自己的查询协议。[异步句柄实现](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/UqpServingQueryResource.java)

---

## 9 可观测性与测试

### 9.1 指标与告警

| 来源 | 运行时可观察的行为 |
|---|---|
| 网关 | JMX exporter 映射配置加载失败、配置与在线快照年龄、占位绕过、审计丢弃等指标。排查请求耗时、鉴权或 4 KiB 流头判断时，需查对应日志、审计或另配采集。[网关导出规则](../uqp-platform/deploy/k8s-local/docker/gateway-jmx-exporter.yaml) |
| Proxy | `uqp_adapter_running_queries` 统计本实例，`uqp_adapter_rejected_total{reason}` 区分并发已满与结果缓存已满。指标没有按 CID 拆分。[AdapterMetrics](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/AdapterMetrics.java) |
| Meter | `uqp_usage_meter_processed_total{meter,result}` 记录处理结果，另有 Redis 重试、计量兜底释放占位和事件年龄。事件年龄衡量正在处理的完成记录；检查 Kafka 实际积压还需看各分区消费组位点。[MeterMetrics](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/MeterMetrics.java) |

生产 Chart 的 PodMonitor 与 PrometheusRule 分别启用，默认关闭。两者开启后生成 4 个 PodMonitor 和包含 15 条规则的 PrometheusRule。内置规则监测 Meter 事件年龄超过 30 秒、在线快照年龄超过 120 秒等条件；网关 p99 和证书即将到期需由现场接入采集与告警。[规则与持续时间](../uqp-platform/deploy/k8s-production/chart/templates/monitoring.yaml) · [告警处置](../uqp-platform/deploy/k8s-production/README.md#72-内置-prometheus-告警规则速查)

### 9.2 扩展点契约测试与关键 E2E 用例

**内核扩展点契约测试（随上游升级必跑）**：

| 编号 | 契约验证项 |
|---|---|
| F1 在线网关无库启动 | 关闭网关数据存储启动在线实例。分别在首次加载有效快照与密钥前后请求 `/uqp/readyz`，验证从 503 转为 200。 |
| F2 转发签名注入 | `ProxyServerModule` 绑定自定义 `UqpForwardJwtSigner` 生效，且普通 HTTPS 客户端不触发客户端证书校验 |
| F3 路由拦截与禁回退 | `ProxyRequestInterceptor.beforeRoute` 改写头与直达 Headless Adapter 生效；`shouldRecordQueryHistory=false` 不写 `query_history`；Trino 未知 `queryId` 翻页回 404 不回退默认组 |
| F4 大页流式传输与占位 | 分别返回带 `nextUri` 的页、可识别的终态页、前缀不足的页和非 200 响应。核对分析网关对前两者的续租与释放，后两者应保留占位。 |

**关键端到端（E2E）用例**：

| 编号 | 场景 | 核心预期 |
|---|---|---|
| E1 分析全链路 | 人 token（`POST /uqp/v1/token` + 12h 有效）与服务账号经 `bd-cli`/JDBC 查 Trino/Spark/MySQL（同集群 + 跨集群 mTLS） | 认证、表权限、资源组、流式翻页、跨集群 `nextUri` 全部通过；审计提交与完成记录按 `queryId` 关联 |
| E2 分析占位与异步用量 | 暂停 Meter，分别取可识别的终态页、前缀不足的页和错误页，再恢复消费者并重放同一条可计量完成事件 | 网关仅对确认的终态释放占位。后两种响应可能保留占位并继续占用并发额度。恢复后核对占位清理和实际用量，重放正用量事件只应计费一次。 |
| E3 Redis 中断时区分两个入口 | 在隔离环境保持有效快照、原 Proxy 和数据源可用，令 Redis 不可用。用另一在线网关取原查询页，并分别从在线、分析入口提交新查询 | 原查询继续由原 Proxy 返回分页。已授权的在线只读查询可以新建；需要 Redis 占位的分析查询应返回 503。分别检查网关 HTTP 状态和查询结果。[在线路径回归用例](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/test/java/io/trino/gateway/uqp/api/TestUqpProxyInterceptorServing.java) |
| E4 数据源 `cid` 与凭据刷新 | 在 Console 登记 `cid=501` 的两套账号，给在线账号授权，再分别轮换数据库密码和 Console 中对应的凭据 | 等待分析配置、在线快照和相应 Proxy 的凭据刷新，分别以分析和在线身份新建查询，用数据库连接记录核对实际账号。 |
| E5 Proxy 排空 | 滚动 Spark Proxy，同时维持一条短于排空期限的分页查询 | 就绪探针先返回 503，预排空宽限期结束后拒绝新提交。原查询在归属实例上继续翻页。另用长查询确认排空超时会被取消。 |
| E6 Agent 输出与历史 | 提交写语句；对只读查询分别触发预览行数上限、落盘字节上限，再检查本地历史 | 写语句被拒。超过预览行数后检查落盘结果；超过落盘上限后检查取消、保留的完整行以及空的 `rowCount`，见 §10.1。 |
| E7 租户 | 两租户共享路由组，分别配置引擎配额；租户 A 的 Trino 配额设为 2，无临时额外名额，资源组容量充足，同时提交 3 条需占位的长查询 | 两条占位后，第 3 条返回 429 `TENANT_QUOTA_FULL`。分别核对 Spark、租户 B 的额度、管理员授权边界和允许清单。变更部门归属后，在分析配置刷新且相应身份信息可用时，用新查询核对计入的租户。 |

<a id="failure-matrix"></a>

### 9.3 依赖故障与恢复

| 故障 | 对请求与状态的影响 | 恢复条件 |
| --- | --- | --- |
| 外部 Trino 路由服务超时或不可用 | 网关在超时预算内（默认 150 ms）回退到经过校验的静态 Trino 路由组。 | 恢复选择器后核对策略与回退审计。 |
| Console 不可用 | 停止配置变更与审批。分析网关可继续使用已加载的配置。在线网关需要可用的授权快照，首次启动且没有本地快照时无法接流。 | 恢复 Console 后核对快照刷新和依赖其凭据的 Proxy。 |
| 自建 Redis 主库不可用 | 需要占位的分析查询在 Redis 写入或副本确认失败时返回 503。Meter 重试未确认记录，已处理的连续位点仍可提交。在线入口的新查询和已有 Proxy 查询的取页独立于 Redis。 | Sentinel 选主且有副本可确认写入后验证准入及原消费组位点。三份数据全丢时按[清零恢复流程](redis-sentinel-production.md#全冷恢复与保证范围)重建 Redis，配额用量从零开始。 |
| Kafka 中断或发送超时 | Kafka 已接收的完成事件可在恢复消费后幂等补计。生产者发送失败或缓冲超时可能漏投，Meter 无法从原主题找回未写入的记录。 | 核对发送失败、分区位点和计量标记。对缺失事件，从已留存的独立收据或可信完成记录补录并对账。[用量归档与补录](../uqp-platform/deploy/usage-archive/README.md) |
| Proxy 进程退出 | 该进程持有的游标和已缓冲的结果页随之丢失。 | 网关确认归属进程消失后按[分页协议](#proxy-page-ownership)返回状态，由调用方判断是否安全重提。 |
| SQL 解析服务不可用 | 需要外部解析的非 Trino 分析查询在无可用缓存时返回 503，Trino 和在线入口使用各自的本地处理路径。 | 恢复解析服务副本并验证解析请求。 |

---

## 10 `bd-cli` 客户端

`bd-cli` 基于官方 `trino-cli` 484 源码（`trinodb/trino` 的 `client/trino-cli` 模块，字节码目标 Java 11）二次开发，单工具覆盖人工大数据处理（交互式 REPL、实时进度条、`--file`、12 种输出格式、大结果流式导出）与 AI Agent 批处理调用，并内置个人本地查询历史与常用书签（“越用越好”）。

### 10.1 源码改造架构与上游最小插桩

UQP 的 CLI 选项、历史和 Agent 输出集中在 `io.trino.cli.bd`。下表列出这些功能接入原客户端的位置。

| 上游文件 | 最小插桩内容 |
|---|---|
| `Trino.java` | 配置文件查找顺序改为 `$BD_CLI_CONFIG` → `$BD_CLI_HOME/config`（默认 `~/.bd-cli/config`）→ 兼容 `~/.trino_config`，用第一个存在的文件、不合并；在 Picocli 根命令注册 `catalogs`、`history`、`save`、`run`、`rerun` 子命令；报错优先显示网关给的原因，连接、TLS、HTTP 拒绝类报错隐藏内部主机名和地址 |
| `ClientOptions.java` | ① `SERVER_DEFAULT` 改为内置网关 K8s 内部 HTTPS 地址（`https://uqp-gateway.uqp.svc.cluster.local:8443`）；② 以 picocli mixin（`BdOptions`）新增 `--cid <id>`（数字映射为 `c<cid>`，Trino 数据源映射为它登记的第一个 catalog，取自缓存的 `GET /uqp/v1/catalogs`；非数字按 catalog 名用；与 `--catalog` 互斥，调用方不感知连接与密码）、`--read-only`、`--max-rows`、`--max-cell-chars`、`--max-output-bytes`、`--output-file`、`--agent`、`--session-id`；③ 帮助里隐藏 `--server`、`--network-logging` 与 URL 参数（仍可用） |
| `Console.java` | 启动时调 `BdCli.prepare`：应用上面的选项，地址和 token 在命令行与配置文件都没给时取 `BD_CLI_SERVER`、`BD_CLI_TOKEN`，并应用网关 TLS 信任设置（`BdTlsSupport`）；交互提示符 `PROMPT_NAME` 改为 `bd`（如 `bd:c30.sales>`）；REPL 交互命令扩展支持 `CATALOGS`、`HISTORY`（取代上游的输入历史列表）、`SAVE`、`RUN`、`RERUN`、`CID <id>`，都以 `;` 结尾；每条语句结束（含提交即被拒）由 `BdAgentGuard` 写本地历史和 Agent 摘要行 |
| `Query.java` | stdout 达到行数或字节上限时，有 `--output-file` 就继续写该文件，Agent 的自动临时文件按下文容量上限处理。没有文件接收剩余行时，通过 `client.close()` 取消后端查询。单个文本值过长只截短显示。 |
| `TableNameCompleter.java` | 检测到当前 catalog 为非 Trino（如匹配 `c\d+` 或本地缓存的目录引擎非 `TRINO`）时跳过后台 `SHOW FUNCTIONS` 与 `information_schema` 补全探测，避免产生无意义拒绝日志 |

独立包 `io.trino.cli.bd.*` 的 4 个核心类：
- <a id="cli-trust"></a>**`BdTlsSupport`** 合并 JVM 默认信任库与 `BD_CLI_CA_FILE` 提供的证书，后者未配置时可读 `/etc/uqp/ca/ca.crt`。显式 `--truststore-path` 或 `--use-system-truststore` 使用选定信任库。可选本地构建配置能嵌入 `uqp-ca.crt`，生产发行包检查 JAR 不含该证书。
- **`BdCatalogClient`**：调用网关 `GET /uqp/v1/catalogs`（§2.3），本地缓存目录映射 `[{cid, catalog, name, engine, dialect}]`，支撑 `bd-cli catalogs [--output-format JSON]`，让 AI Agent 写 SQL 前准确确认各 `cid` 所属方言，同时供 `--cid` 换 catalog 和历史记录回填 `engine`。
- **`BdAgentGuard`**：开启 `--agent` 后按以下规则运行。
  - 注入 `X-Uqp-Read-Only: true`（网关侧 §2.4 强制拒绝一切写语句）；`source` 设为 `bd-cli-agent`，`clientInfo` 带入 `--session-id`；
  - 默认按 JSON 逐行输出，关闭进度、主题和分页器。这些选项及 `--source` 均可显式覆盖。Agent 始终关闭自动建议。[参数处理](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdCli.java#L143)
  - stdout 默认最多输出 200 行、65,536 字节。单个文本值超过 500 个字符时追加 `...[truncated]`。可分别通过 `--max-rows`、`--max-output-bytes`、`--max-cell-chars` 调整。有输出限制且未指定 `--max-buffered-rows` 时，缓冲最多 1,000 行，若设了行数上限则最多缓冲 `max-rows+1` 行。[输出与缓冲设置](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdCli.java#L164)
  - 要保存完整结果，显式传入 `--output-file`。省略时，Agent 在启用输出限制的情况下使用 `$BD_CLI_HOME/tmp/<queryId>.jsonl`（默认在 `~/.bd-cli` 下，POSIX 文件权限为 `0600`）。临时文件默认最多 16 MiB，可用 `BD_CLI_MAX_SPILL_BYTES` 调整。超过上限即取消查询，只保留已写完的 JSON 行；连一行也未写完时删除文件。每次创建临时文件前清理超过 24 小时的同类文件。[文件选择](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdAgentGuard.java#L109) · [超限处理](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdAgentGuard.java#L411)
  - 末行 JSON 包含 `queryId`、`cid`、`engine`、`elapsedMs`、`rowCount`、`truncated`、`outputFile` 和 `warning`。对返回结果集的查询，读到末尾后 `rowCount` 才是总行数；提前取消或失败时为 `null`。即使有 `outputFile`，也要检查 `warning` 是否提示只保存了部分结果。查询失败时另带 `error{code, message}`，优先用网关消息开头方括号里的错误码，缺省时用 Trino 的 `errorName`。[错误处理](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdAgentGuard.java#L169) · [摘要生成](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdAgentGuard.java#L213)
- **`BdHistoryStore` & `BdHistoryCommand`**：见 §10.2。

### 10.2 个人本地查询历史与常用书签（SQLite）

当 `BD_CLI_WORKSPACE_URL` 已设置，`save` 和 `run` 默认访问 Workspace 的已保存查询，显式 `--local` 选择下述本机书签。个人分析沿用 Gateway 的身份、资源组、并发与计量，工作台负责查询归属、ACL 和版本。详见[跨端分析及容量基线](workspace-cli.md)。

本机维护单文件 SQLite 历史库（路径 `$BD_CLI_HOME/history.db`，默认 `~/.bd-cli/history.db`，权限 `0600`）：
- 本地磁盘使用 SQLite WAL，检测到网络文件系统时使用 DELETE 日志模式。CLI 在查询收尾时同步写历史，遇到数据库锁可等待最多 3 秒；写入失败时向 stderr 提示，保留原查询状态。[数据库设置](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdHistoryStore.java#L191) · [历史写入](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdCli.java#L292)
- 历史库保存 SQL 文本和截短的错误消息，不单独保存登录凭据或结果行。SQL 字面量、注释及错误消息中的敏感值会随文本保存。单条 SQL 超过 64 KiB 时截断并置 `sql_truncated=1`。每 100 条历史记录清理一次，仅保留 90 天内最新的 10,000 条；书签不自动清理。[入库字段与容量限制](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdHistoryStore.java#L346)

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

常用子命令

| 命令 | 作用 |
|---|---|
| `bd-cli catalogs` | 调网关 `GET /uqp/v1/catalogs`，列出开放 `cid`/catalog 与引擎方言 |
| `bd-cli history [--cid c30] [--status ok\|fail] [--search orders] [--limit 20]` | 查最近历史或经 FTS5 按表名/关键词全文检索 |
| `bd-cli history top [--cid c30] [--table orders] [--days 30] [--limit 10]` | 按「使用频次 × 近期衰减（半衰期 14 天）」推荐本人高频成功 SQL 与常用表（JSON 输出为 `{queries, tables}`） |
| `bd-cli rerun <id> [--dry-run]` | 还原原 `cid` 与 `schema` 重跑历史查询 |
| `bd-cli save <name> --workspace --catalog <catalog> --sql <SQL> --agent` | 创建工作台个人查询，返回 ID 和浏览器链接 |
| `bd-cli workspace list --agent`、`bd-cli workspace get <id> --sql --agent` | 查看获授权的查询列表，或按 ID 取最新定义 |
| `bd-cli run <id> --workspace --agent` | 以本人身份对原数据源只读执行当前版本 |
| `bd-cli save <name> --local (--from <id> \| --sql <SQL> [--cid …] [--schema …]) [--desc "…"] [--tags …]` | 固化本地书签 |
| `bd-cli run <name> --local [--var dt=2026-11-30] [--dry-run]` | 运行本地书签，替换变量并累加 `use_count` |
| `bd-cli history export <file>` / `import <file>` | 导出全部书签，以及最近最多 10,000 条执行成功且 SQL 文本完整的历史记录。导入时保留较新的书签，跳过已有历史。[导出筛选](../uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/BdHistoryStore.java#L633) |

### 10.3 构建裁剪、AppCDS 加速与容器持久化

- **体积裁剪**：`trino-cli` 484（JDK 25 编译、bytecode release 11，运行时需 Java 11+）；Maven Shade 打包过滤裁剪 `sqlite-jdbc` 非目标架构原生库，仅留 `Linux/x86_64` 与 `Linux/aarch64`（整包约 18MB），CI 针对目标镜像校验 `glibc` 兼容性。
- 客户端镜像构建时生成 `/usr/lib/bd-cli/bd-cli.jsa`，启动脚本使用该归档并设置 `-XX:TieredStopAtLevel=1`。首次查询还涉及网关和本地历史库，耗时需在实际环境测量。[客户端镜像配置](../uqp-platform/deploy/k8s-local/docker/Dockerfile.client)
- **无状态容器持久化**：云端开发机默认写持久化 `~/.bd-cli/history.db`；无状态 Agent 容器通过挂载 PVC 至 `$BD_CLI_HOME` 或任务起止 `import/export` 留存个人历史。
- 切换 bd-cli 版本前，退出客户端并备份整个 `$BD_CLI_HOME`。需要交替使用新旧版本时，为每个版本指定独立的 `BD_CLI_HOME`，避免旧版保存书签时留下过期的 catalog。

---

## 11 租户

本章给出配置库约束、租户解析和 Console 请求边界。配额计数见[原子脚本](#quota-scripts)。

### 11.1 数据结构与保存校验

`uqp_tenant` 保存租户标识与 Trino、Spark 基础配额。`uqp_tenant_admin` 以 `(tenant, account)` 记录管理权限，同一人可管理多个租户。`uqp_tenant_member` 以 `(kind, value)` 唯一标识一个人的显式归属或一个部门的归属。`uqp_tenant_allow` 记录租户可用的 Trino 路由组和 Spark Engine。V5 增加 VIP 等级与隔离声明，专属入口地址存放于 `uqp_tenant_gateway`。查询是否消耗并发按 §3.3 判定。[租户基础表](../uqp-platform/uqp-console/src/main/resources/db/migration/V1__console_tables.sql) · [配置库迁移](../uqp-platform/uqp-console/src/main/resources/db/migration)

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
- 删除前须移除人员和部门归属、迁出或删除服务账号，并处理完处于 `PENDING` 或 `DELIVERY_PENDING` 的审批申请。任一项仍存在时返回 `409 IN_USE`。公共租户受保护。删除其他租户时一并清理其规则、资源组、管理员和允许清单等配置；已移除归属的人员按 §11.2 重新匹配。[删除检查与清理](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/uqp-console/src/main/java/io/uqp/console/api/TenantHandler.java#L487)

<a id="tenant-resolution"></a>

### 11.2 定租户（分析网关）

- 网关用配置快照里的 `uqp_tenant_member` 和服务账号的 `tenant` 列定租户（§2.1）；允许清单在 `console` 保存资源组时强校验，并在分析网关启用 Trino 路由策略时作为动态路由护栏校验候选路由组（§2.5）。
- 服务账号取账号所属租户。分析网关处理个人查询时先解析企业身份；身份缓存未命中且配置了 HR 地址时，即便有显式 `PERSON` 归属也会请求 HR。HR 返回 404 时部门路径为空；暂时失败时可沿用上一次成功的身份。随后按 `PERSON`、从最近一级向上查到的首个 `DEPT`、`public` 的顺序确定租户。显式个人归属在部门未知时仍然生效。[查询入口](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java#L675) · [企业身份与缓存](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultAccessAuthorizer.java#L116) · [租户匹配](https://github.com/jixianyihao/uqp-gateway/blob/7f2809c6bbfae02790342fff31d0b24638d3588a/uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/tenant/TenantResolver.java#L46)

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

</details>
