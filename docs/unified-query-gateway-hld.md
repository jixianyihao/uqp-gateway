# 基于 Trino Gateway 的统一多引擎查询平台 — 概要设计（HLD）

## 0 文档说明与术语表

本文描述统一多引擎查询平台（UQP）的总体架构、角色与安全边界、请求链路、租户隔离、Trino 原生路由复用与故障隔离设计。产品需求见 [需求与控制台产品说明](requirements.md)，接口、配置、数据库 DDL 与协议规约见 [详细设计（LLD）](unified-query-gateway-lld.md)，组件与部署索引见 [架构与查询链路](architecture/README.md)。

| 术语 | 含义 |
| --- | --- |
| 分析网关（`uqp-gateway`） | 基于 `trino-gateway` + `uqp-gateway-plugin`（`uqp.mode=analytic`），承接个人、调度、BI 与 AI Agent 查询，负责认证、表权限、租户与资源组治理、Redis 并发占位、Trino 原生路由复用与零拷贝流式翻页 |
| 网站网关（`uqp-gateway-serving`） | 同网关镜像独立部署（`uqp.mode=serving`），**零 PostgreSQL、零 Redis 依赖**；每 30 秒从 Console 拉取只读快照，做服务账号 JWT 验签、`cid` 白名单、词法只读硬拦截与 Adapter 粘滞转发 |
| Adapter | 无 Redis 执行代理（K8s Deployment + Headless Service）：`uqp-spark-adapter` 对接 Spark Connect，`uqp-db-adapter`（分析池 / 网站池 / 租户独占池）对接 MySQL/ClickHouse/Doris；凭 `queryId` 中的 `bootId + groupSlug` 实现翻页粘滞 |
| Console（`uqp-console`） | 治理控制面：管理数据源目录与双用途加密凭据、租户/VIP/隔离/配额、审批闭环、Trino 路由策略、Trino 兜底资源组、服务账号与审计回退；**严格保持零 Kubernetes RBAC**，容器编排统一交由 Helm + GitOps |
| 租户 | 业务线治理主体（及平台内置兜底的 `public` 租户）；拥有引擎并发配额、允许转发组/Spark 池白名单、VIP 等级与 6 维隔离态势 |
| `TrinoRoutingPolicyAdapter` | UQP 对 `trino-gateway` 原生 `RoutingGroupSelector`（`FILE` MVEL / `EXTERNAL` HTTP）的高内聚护栏包装器：负责策略热加载（`OFF`/`SHADOW`/`CANARY`/`ACTIVE`）、请求脱敏、租户允许清单校验、只紧不松会话属性与超时降级 |
| 数据源（`cid`） | 全局唯一编号标识的底层数据源；Console 加密托管 `analytic` 与 `serving` 两套凭据并维护租户授权列表，调用方不感知连接串与密码 |
| 占位 | 分析网关在 Redis 中为运行中业务表查询记录的并发槽位，翻页窥探流头 ≤ 4KB 识别终态后立即释放 |

## 1 目标与范围

**目标**
1. **统一入口、数据面极薄**：五引擎查询统一走标准 Trino 协议；翻页 100% 零拷贝流式透传（窥探流头 ≤ 4KB 当场释放占位）；网站网关与所有 Adapter 零 Redis，网站网关零 PG。
2. **高内聚低耦合、最大化复用上游**：不修改 `trino-gateway/gateway-ha` 核心调度逻辑，直接复用上游 `RoutingGroupSelector`（`FILE` / `EXTERNAL`）与 `QueryCountBasedRouterProvider`，平台治理收敛在 `uqp-gateway-plugin` 独立模块。
3. **控制面与容器编排解耦**：`uqp-console` 保持零 Kubernetes RBAC（`automountServiceAccountToken: false`），专注治理数据、凭据托管、审批闭环与热配置发布；容器扩缩容与网络隔离由 Helm Chart / GitOps 声明式管理。
4. **租户治理与多维隔离**：支持 VIP 保障等级（`uqp.vip`）、6 维隔离声明、池级 DB Adapter 独立令牌凭据隔离、默认资源组只读与租户内/租户级两层临时提额。
5. **全链路异步计量与审计**：网关、Trino、Adapter 异步发事件至 Kafka；`uqp-usage-meter` 幂等累加 Redis 1d/7d 限流计数并兜底释放占位，`uqp-usage-archive` 归档五引擎明细至 Iceberg。

**明确不做**：在 Console 内直连 K8s API 编排容器或执行 `exec`；为 DB/Spark 做分组规则或外部路由决策；跨引擎 JOIN 与无感 SQL 改写；列/行级细粒度权限；`10ms` 级 C 端 OLTP 核心点查；经网关提交 PySpark 作业。

## 2 总体架构

### 2.1 数据面分层架构

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["分析客户端\nbd-cli / JDBC / BI / 调度 / Agent"]
    W["网站与数据产品\n标准 Trino 协议"]
  end

  subgraph L2["L2 · 统一网关（同镜像双模式）"]
    GW["分析网关\nuqp-gateway (analytic)"]
    GWS["网站网关\nuqp-gateway-serving (serving)"]
  end

  subgraph L3["L3 · 执行代理（零 Redis）"]
    SPA["Spark Adapter\nuqp-spark-adapter"]
    DBA["DB Adapter · 分析 / 租户独占池\nuqp-db-adapter"]
    DBAS["DB Adapter · 网站池\nuqp-db-adapter"]
  end

  subgraph L4["L4 · 计算引擎与数据源"]
    TR["Trino 集群组\n(QueryCountBasedRouter)"]
    SCS["Spark Connect 池"]
    DB1[("业务库 · 分析\nMySQL / Doris / CK")]
    DB2[("业务库 · 网站只读\nMySQL / Doris / CK")]
  end

  U --> GW
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1
  W --> GWS --> DBAS --> DB2
  GWS -->|授权 Trino cid| TR
```

### 2.2 控制面、热同步与异步计量架构

```mermaid
flowchart LR
  subgraph CP["控制面（零 K8s RBAC）"]
    ADM["平台 / 租户管理员"] --> CON["uqp-console\n9/5 工作台 · 审批闭环"]
    CON --> PG[("PostgreSQL 15\n配置 / 密文凭据 / 审批 / 审计")]
    CON -->|"Trino 兜底树"| TRDB[("Trino RG DB")]
    PG -.->|"10s 热重载"| GWA["分析网关"]
    CON -.->|"30s 只读快照 (serving token)"| GWS2["网站网关"]
    CON -.->|"池级隔离凭据 (adapter-<pool>)"| DBA2["DB Adapter"]
  end

  subgraph GOV["分析准入与 Trino 路由"]
    GW2["分析网关"] --> ENT["企业 SSO / HR / 权限中心"]
    GW2 --> SP["uqp-sql-parser"]
    GW2 --> RD[("Redis\n并发占位与 1d/7d 用量")]
    GW2 -.->|"原生 RoutingGroupSelector\nOFF/SHADOW/CANARY/ACTIVE"| EXT["MVEL 规则 / 外部路由服务"]
  end

  subgraph AP["异步计量与审计"]
    SRC["网关 / Trino / Adapter"] -.-> KF[["Kafka"]]
    SC["Spark Connect Driver"] -.->|stage CPU| KF
    KF --> UM["uqp-usage-meter"] --> RD
    KF --> AR["uqp-usage-archive"] --> LAKE[("Iceberg / S3")]
  end
```

### 2.3 组件职责一览

| 平面 | 组件 | 核心职责与依赖边界 |
| --- | --- | --- |
| 客户端 | `bd-cli` | 基于 `trino-cli` 484，支持 `--cid`、Agent 只读与三道截断、SQLite 本地历史与书签 |
| 数据面 | `uqp-gateway` | 分析入口：认证、表权限、租户与配额、Redis 占位、Trino 原生 `RoutingGroupSelector` + 护栏、`QueryCountBasedRouter`、零拷贝 4KB 窥探翻页、RS256 转发签名 |
| 数据面 | `uqp-gateway-serving` | 网站入口：零 PG、零 Redis；Console 只读快照授权、服务账号 `cid` 白名单、词法只读硬拦截、Adapter `bootId` 粘滞路由 |
| 数据面 | `uqp-sql-parser` | Python + `sqlglot`，仅承接分析侧非 Trino SQL 表提取与读写判定 |
| 数据面 | `uqp-spark-adapter` | Trino 协议转 Spark Connect（gRPC/Arrow），零 Redis，10s 排空前宽限 + 1800s 排空 |
| 数据面 | `uqp-db-adapter` | JDBC 流式执行 MySQL/ClickHouse/Doris 并实施护库限制，零 Redis；按池挂载独立令牌与 `X-Uqp-Adapter-Pool` 头拉取凭据，10s 排空前宽限 + 120s 排空 |
| 控制面 | `uqp-console` | Javalin HTTPS 8443：数据源与 AES-256-GCM 凭据托管、租户/VIP/隔离/配额、Trino 路由策略与双轨试算、审批闭环、Trino 兜底树同步、对象级审计回退；**零 K8s RBAC** |
| 异步面 | `uqp-usage-meter` / `uqp-usage-archive` | 消费 Kafka 完成事件：前者幂等累加 1d/7d 用量并兜底释放占位，后者归档五引擎明细至 Iceberg |

## 3 身份、安全与隔离边界

1. **双通道入口认证**：个人账号通过企业 SSO token 认证并在配置库缓存 12 小时会话映射；服务账号使用 Console 签发的 RS256 JWT（支持多发、单条吊销与按人吊销）。
2. **分入口来源控制**：分析入口与网站入口各自维护独立 CIDR 白名单；`http-server.process-forwarded=false`，直连取真实 TCP 对端地址。
3. **网关到后端信任**：后端只认网关签发的 5 分钟 RS256 转发 JWT，网关剥离客户端伪造头并覆盖真实账号、租户、资源组、`uqp.vip` 标签与单查询上限。
4. **DB Adapter 池级凭据隔离**：`uqp-console` 扫描 `uqp-internal-tokens` 目录中的 `adapter`（共享）与 `adapter-<poolName>`（独占池）令牌文件；当 `uqp_adapter_group.owner_tenant` 绑定特定租户且数据源配置了 `uqp_datasource_tenant_grant` 白名单时，独占池只能读取所属租户被授权的凭据，越权返回 `403 POOL_DATASOURCE_DENIED`。
5. **零 K8s RBAC 控制面**：`uqp-console` Pod 禁用 ServiceAccount Token 自动挂载，不请求 Kubernetes API；容器镜像、副本数、NetworkPolicy 与独立租户池由 Helm Chart 统一版本化发布。

## 4 查询请求与 Trino 原生路由链路

### 4.1 分析请求准入与四阶段 Trino 路由
1. **认证与定租户**：校验 token 与来源网段 → 按服务账号归属或 HR 部门最深匹配确定唯一租户、VIP 等级与允许转发组白名单。
2. **解析与表权限**：元数据探测（`SHOW`、`DESCRIBE`、`information_schema`、`system.jdbc`）跳过表权限与占位；业务表 SQL 按引擎解析（Trino 内置，非 Trino 调 `uqp-sql-parser`）并逐表校验权限。
3. **资源组匹配与引擎选路**：
   - **DB / Spark**：直接按数据源绑定与资源组 `spark_pool` 路由，不经过分组路由扩展；
   - **Trino**：先按租户分组规则（或默认资源组）确定静态转发组，再经 `TrinoRoutingPolicyAdapter` 复用上游 `RoutingGroupSelector`：
     - 支持 `OFF`（纯静态）、`SHADOW`（异步旁路评估与差异指标/审计，不改实际路由）、`CANARY`（按稳定哈希百分比灰度生效）、`ACTIVE`（全量生效）；策略由配置库 `uqp_trino_routing_policy` 每 10 秒热更新。
     - 调用上游选择器前剥离 `Authorization`、`Cookie`、`Proxy-Authorization`、`X-Forwarded-*` 及客户端伪造 `X-Uqp-*`/`X-Trino-*` 头，注入验真上下文（`X-Uqp-Tenant`、`X-Uqp-Resource-Group`、`X-Uqp-Workload`、`X-Uqp-Vip-Tier`、`X-Uqp-Allowed-Groups`）。
     - 返回后强制执行安全护栏：目标转发组必须属于租户允许清单；`X-Trino-Session` 仅允许收紧单查询上限；禁止注入 `uqp.*` 保留标签；超时或异常自动 Fail-Safe 回退静态转发组。
     - 目标转发组内启用上游 `QueryCountBasedRouterProvider`，按集群运行/排队查询数动态选择负载最低的健康 Trino 集群。
4. **Redis 并发占位**：业务表查询先扣租户共享额度（含全租户共享临时提额），满额时具名专属提额账号可使用专属名额，耗尽返回 `429`。

### 4.2 零拷贝翻页与 Adapter 粘滞寻址
- **零拷贝流头窥探**：翻页 `GET /v1/statement` 使用 Servlet `AsyncContext` 32KB 流式透传，仅窥探流头 ≤ 4KB 判断 `nextUri`，识别终态或 `DELETE` 取消即当场释放 Redis 占位；续租按 55 秒去重节流。
- **Adapter 纯 `bootId` 粘滞路由（零 Redis）**：Adapter 签发 `yyyyMMdd_HHmmss_nnnnn_uqpa<boot32hex><nonce32hex>z<groupSlug>z`，网关凭 `bootId + groupSlug` 通过 Headless DNS 与 `/livez` 定位原实例；对新扩容 `bootId` 保留 8 秒 DNS 传播宽限期（返回可重试 `503`），避免 `maxSurge` 滚动发布误判 `410`。

## 5 租户治理、配额与审批闭环

- **租户可见性隔离**：`public` 租户由平台管理员独占管理，非平台管理员不可见、不可选、不可指派管理员。
- **默认资源组只读与租户内上限**：租户管理员只能查看本租户总配额与默认资源组，修改默认资源组由后端返回 `403 PLATFORM_ADMIN_ONLY`；租户内临时提额硬校验不得超过租户总并发与默认资源组用量上限。
- **审批闭环**：租户管理员通过 `/api/v1/approvals` 发起 `TENANT_QUOTA`、`TENANT_EXTRA_CONCURRENCY`、`RESOURCE_ISOLATION`、`RESOURCE_SCALE` 申请；平台管理员批准时，Console 在同一事务内自动调用对应治理 Handler 落库并写审计（容器扩缩容保留为已批准的 Helm 变更记录）。

## 6 故障处理与降级

| 故障对象 | 影响范围 | 处理与恢复 |
| --- | --- | --- |
| 外部 Trino 路由服务超时/不可用 | 无感知（受控于 `timeoutMs`，默认 150ms） | `TrinoRoutingPolicyAdapter` 自动 Fail-Safe 回退静态转发组并记录审计 |
| `uqp-console` 宕机 | 暂停新增/修改配置与审批；新起网站网关首次拉快照受阻 | 已运行分析网关（保留内存快照）、网站网关（保留本地缓存）、Adapter 与 Trino 照常服务 |
| 公共 Redis 故障 | 仅影响分析侧并发占位与 1d/7d 限流（网站网关与所有 Adapter **零影响**） | 启用过租户临时并发的引擎返回 503，其余分析查询按降级策略处理；已提交 Adapter 查询正常翻页 |
| 公共 Kafka 故障 | 审计与计量落库延迟（不影响在线查询与占位释放） | 生产端短时缓冲，恢复后 `uqp-usage-meter` 幂等补齐 |
| Adapter 单 Pod 退出 | 该 Pod 持有的在途游标与末页丢失 | 网关确认原 `bootId` 消失后返回 `410 ADAPTER_OWNER_GONE`，客户端按幂等性决定是否重提 |
| `uqp-sql-parser` 故障 | 仅非 Trino 分析查询返回 503（Trino 与网站入口零影响） | 多副本自动恢复 |

## 7 `trino-gateway` 扩展点与企业边界 SPI

在 `trino-gateway/gateway-ha` 中保持极简代理扩展点（无库启动、`ProxyRequestAuthenticator`、`ProxyRequestInterceptor`、`ProxyRequestHandler` 零拷贝 4KB 流头窥探），并**直接复用上游原生 `RoutingGroupSelector` 与 `QueryCountBasedRouterProvider`**。对外企业边界收敛为 4 个 SPI 与 Adapter 内部引擎驱动接口：

| SPI / 扩展点 | 默认实现 | 可扩展 / 替换为 |
| --- | --- | --- |
| `TokenAuthenticator` | 个人 SSO 映射 + Console 服务账号 JWT | 企业其他 SSO / IAM |
| `AccessAuthorizer` | 企业 HR 组织 + 权限中心表级角色 | ABAC / Ranger / OPA |
| `DataSourceCatalog` | Console `cid` 目录与 AES-256-GCM 凭据 | 企业资产平台 + KMS / Vault |
| `AuditPublisher` | Kafka 异步审计主题 | 企业统一审计总线 |
| `RoutingGroupSelector` / `RoutingManager`（上游原生） | 静态资源组路由 + `QueryCountBasedRouter` | 上游 `FILE` MVEL、`EXTERNAL` 智能路由服务或自定义 Guice 绑定（经 `TrinoRoutingPolicyAdapter` 护栏） |
| `QueryEngineDriver`（Adapter 内部） | Spark Connect、JDBC（MySQL/CK/Doris） | 其他 SQL 引擎驱动 |
