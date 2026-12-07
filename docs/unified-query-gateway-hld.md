# 基于 Trino Gateway 的统一多引擎查询平台 — 概要设计（HLD）

## 0 文档说明与术语表

完整术语与全链路治理流程以 [概念与流程框架（术语唯一出处）](concepts.md) 为准。本文描述统一多引擎查询平台（UQP）的总体架构、角色与安全边界、请求链路、租户隔离、Trino 原生路由复用与故障隔离设计。产品需求见 [需求与控制台产品说明](requirements.md)，接口、配置、数据库 DDL 与协议规约见 [详细设计（LLD）](unified-query-gateway-lld.md)，组件与部署索引见 [架构与查询链路](architecture/README.md)。

下表仅列核心架构组件（其余平台概念见 [concepts.md §2](concepts.md#2-术语表)）：

| 组件 | 含义 |
| --- | --- |
| 查询网关（`uqp-gateway`） | 基于 `trino-gateway` + `uqp-gateway-plugin`，统一承接人工查询、调度作业、BI 与智能体查询，负责认证、表权限、定租户与资源组、Redis 并发占位、Trino 路由策略复用与零拷贝流式翻页 |
| Proxy 组（Spark Proxy / DB Proxy） | 无 Redis 执行代理组（K8s Deployment + Headless Service，`uqp_adapter_group`）：Spark Proxy（`uqp-spark-adapter`）对接 Spark Engine（Spark Connect），DB Proxy（`uqp-db-adapter`，支持共享与租户独占实例）对接 MySQL / ClickHouse / Doris；凭 `queryId` 中的 `bootId + groupSlug` 实现翻页粘滞 |
| Console（`uqp-console`） | 治理控制面：管理数据源目录与加密凭据、租户配额/允许清单/隔离策略声明/VIP 等级、审批闭环、Trino 路由策略、Trino Engine 保护上限（底层写入 Trino 原生资源组）、服务账号与审计回退；**严格保持零 Kubernetes RBAC**，容器编排统一交由 Helm + GitOps |
| `TrinoRoutingPolicyAdapter` | UQP 对 `trino-gateway` 原生 `RoutingGroupSelector`（`FILE` MVEL / `EXTERNAL` HTTP）的高内聚护栏包装器：负责 Trino 路由策略热加载（`OFF`/`SHADOW`/`CANARY`/`ACTIVE`）、请求脱敏、租户允许清单校验、只紧不松会话属性与超时降级 |

## 1 目标与范围

**目标**
1. **统一入口、数据面极薄**：五引擎查询统一走标准 Trino 协议；翻页 100% 零拷贝流式透传（窥探流头 ≤ 4KB 当场释放占位）；在线网关（`uqp-gateway-serving`）与所有 Proxy 组零 Redis，在线网关零 PG。
2. **高内聚低耦合、最大化复用上游**：不修改 `trino-gateway/gateway-ha` 核心调度逻辑，直接复用上游 `RoutingGroupSelector`（`FILE` / `EXTERNAL`）与 `QueryCountBasedRouterProvider`，平台治理收敛在 `uqp-gateway-plugin` 独立模块。
3. **控制面与容器编排解耦**：`uqp-console` 保持零 Kubernetes RBAC（`automountServiceAccountToken: false`），专注治理数据、凭据托管、审批闭环与热配置发布；容器扩缩容与网络隔离由 Helm Chart / GitOps 声明式管理。
4. **租户治理与多维隔离**：通过租户允许清单、**按租户独占网关**（分析入口 / 在线入口，`uqp_tenant_gateway` + `uqp.owner-tenant` + Helm `dedicatedGateways` 双向门禁）、独占 Proxy 组（`owner_tenant` + DB Proxy 独立令牌凭据隔离）、默认资源组只读、资源组按引擎并发与两层临时提额实现运行态治理；控制台隔离表单已收口为「共享 / 独占」（`SHARED` / `DEDICATED`），其余未自动拆分的隔离声明与 VIP 等级（`uqp.vip`）当前为声明/透传，完整对照见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状)。
5. **全链路异步计量与审计**：网关、Trino Engine、Proxy 组异步发事件至 Kafka；`uqp-usage-meter` 幂等累加 Redis 1d/7d 限流计数并兜底释放占位，`uqp-usage-archive` 归档五引擎明细至 Iceberg。

**明确不做**：在 Console 内直连 K8s API 编排容器或执行 `exec`；为 DB/Spark 做外部动态路由决策（分组规则对 Trino / Spark / 直连 DB 三类引擎统一生效用于定资源组，外部动态路由仅适用于 Trino）；跨引擎 JOIN 与无感 SQL 改写；列/行级细粒度权限；`10ms` 级 C 端 OLTP 核心点查；经网关提交 PySpark 作业。

## 2 总体架构

### 2.1 数据面分层架构

```mermaid
flowchart LR
  subgraph L1["L1 · 客户端接入"]
    U["统一查询客户端\nbd-cli / JDBC / BI / 调度 / Agent"]
  end

  subgraph L2["L2 · 统一查询网关"]
    GW["查询网关\nuqp-gateway"]
  end

  subgraph L3["L3 · Proxy 组（零 Redis）"]
    SPA["Spark Proxy\nuqp-spark-adapter"]
    DBA["共享 / 租户独占 DB Proxy\nuqp-db-adapter"]
  end

  subgraph L4["L4 · 计算引擎与数据源"]
    TR["Trino Engine\n(QueryCountBasedRouter)"]
    SCS["Spark Engine\n(Spark Connect)"]
    DB1[("直连业务库\nMySQL / Doris / CK")]
  end

  U --> GW
  GW --> TR
  GW --> SPA --> SCS
  GW --> DBA --> DB1
```

### 2.2 控制面、热同步与异步计量架构

```mermaid
flowchart LR
  subgraph CP["控制面（零 K8s RBAC）"]
    ADM["平台 / 租户管理员"] --> CON["uqp-console\n工作台 · 审批闭环"]
    CON --> PG[("PostgreSQL 15\n配置 / 密文凭据 / 审批 / 审计")]
    CON -->|"Trino Engine 保护上限\n(底层写入 Trino 原生资源组)"| TRDB[("Trino 原生资源组库")]
    PG -.->|"10s 热重载"| GWA["查询网关"]
    CON -.->|"Proxy 组隔离凭据 (adapter-<pool>)"| DBA2["DB Proxy"]
  end

  subgraph GOV["查询准入与 Trino 路由"]
    GW2["查询网关"] --> ENT["企业 SSO / HR / 权限中心"]
    GW2 --> SP["uqp-sql-parser"]
    GW2 --> RD[("自建 Redis Sentinel\nuqp-redis (1主2从 · 无PVC)\n并发占位与 1d/7d 用量")]
    GW2 -.->|"原生 RoutingGroupSelector\nOFF/SHADOW/CANARY/ACTIVE"| EXT["MVEL 规则 / 外部路由服务"]
  end

  subgraph AP["异步计量与审计"]
    SRC["网关 / Trino Engine / Proxy 组"] -.-> KF[["Kafka"]]
    SC["Spark Connect Driver"] -.->|stage CPU| KF
    KF --> UM["uqp-usage-meter"] --> RD
    KF --> AR["uqp-usage-archive"] --> LAKE[("Iceberg / S3")]
  end
```

### 2.3 组件职责一览

| 平面 | 组件 | 核心职责与依赖边界 |
| --- | --- | --- |
| 客户端 | `bd-cli` | 基于 `trino-cli` 484，支持 `--cid`、Agent 只读与三道截断、SQLite 本地历史与书签 |
| 数据面 | `uqp-gateway` | 查询网关：认证、表权限、定租户与资源组、配额与 Redis 占位、Trino 原生 `RoutingGroupSelector` + 护栏、`QueryCountBasedRouter`、零拷贝 4KB 窥探翻页、RS256 转发签名 |
| 数据面 | `uqp-sql-parser` | Python + `sqlglot`，承接非 Trino SQL 表提取与读写判定 |
| 数据面 | `uqp-spark-adapter` | Spark Proxy：Trino 协议转 Spark Connect（gRPC/Arrow），零 Redis，10s 排空前宽限 + 1800s 排空 |
| 数据面 | `uqp-db-adapter` | DB Proxy：JDBC 流式执行 MySQL/ClickHouse/Doris 并实施直连库保护规则，零 Redis；按 Proxy 组挂载独立令牌与 `X-Uqp-Adapter-Pool` 头拉取凭据，10s 排空前宽限 + 120s 排空 |
| 控制面 | `uqp-console` | Javalin HTTPS 8443：数据源与 AES-256-GCM 凭据托管、租户配额/允许清单/隔离策略声明/VIP 等级、Trino 路由策略与双轨试算、审批闭环、Trino Engine 保护上限同步（底层写入 Trino 原生资源组）、对象级审计回退；**零 K8s RBAC** |
| 异步面 | `uqp-usage-meter` / `uqp-usage-archive` | 消费 Kafka 完成事件：前者幂等累加 1d/7d 用量并兜底释放占位，后者归档五引擎明细至 Iceberg |

<details>
<summary><strong>高级扩展：独立在线只读入口模式（可选，uqp.mode=serving）</strong></summary>

除核心统一查询主链外，网关镜像另提供可选 `uqp.mode=serving` 独立部署模式（`uqp-gateway-serving` + 可选 `uqp-db-adapter-serving`）：零 PostgreSQL、零 Redis，约每 30 秒从 Console 拉取只读快照，仅面向 `SERVING` 服务账号执行 `cid` 白名单与词法只读硬拦截。控制台已将相关配置项统一收口至各页面「高级选项」折叠区，不影响主架构使用。

</details>

## 3 身份、安全与隔离边界

1. **双通道入口认证**：个人账号通过企业 SSO token 认证并在配置库缓存 12 小时会话映射；服务账号使用 Console 签发的 RS256 JWT（支持多发、单条吊销与按人吊销）。
2. **分入口来源控制**：分析入口与在线入口各自维护独立入口允许网段（CIDR 白名单）；`http-server.process-forwarded=false`，直连取真实 TCP 对端地址。
3. **网关到后端信任**：后端只认网关签发的 5 分钟 RS256 转发 JWT，网关剥离客户端伪造头并覆盖真实账号、租户、资源组、`uqp.vip` 标签与单查询上限（`uqp.vip` 当前为透传标签，供外部动态路由消费，见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状)）。
4. **按租户独占网关双向门禁**：独占网关通过 `uqp.owner-tenant` 仅放行归属租户（非本租户回 `403 TENANT_GATEWAY_MISMATCH`），共享网关读取 `uqp_tenant_gateway` 拒绝已交付独占入口的租户并回传 `endpointUrl`（`403 USE_DEDICATED_GATEWAY`），分析入口与在线入口统一闭环生效。
4. **DB Proxy 独占组凭据隔离**：`uqp-console` 扫描 `uqp-internal-tokens` 目录中的 `adapter`（共享）与 `adapter-<poolName>`（独占 Proxy 组）令牌文件；当 `uqp_adapter_group.owner_tenant` 绑定特定租户且数据源配置了 `uqp_datasource_tenant_grant` 白名单时，独占 DB Proxy 只能读取所属租户被授权的凭据，越权返回 `403 POOL_DATASOURCE_DENIED`。
5. **零 K8s RBAC 控制面**：`uqp-console` Pod 禁用 ServiceAccount Token 自动挂载，不请求 Kubernetes API；容器镜像、副本数、NetworkPolicy 与独立租户资源池由 Helm Chart 统一版本化发布。

## 4 查询请求与 Trino 原生路由链路

### 4.1 分析请求准入与四阶段 Trino 路由
1. **认证与定租户**：校验 token 与入口允许网段 → 按服务账号归属或个人/HR 部门最深匹配确定唯一租户、独占网关门禁、允许清单（Trino 路由组 / Spark Engine 白名单）与 VIP 等级透传标签（见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状)）。
2. **解析与表权限**：元数据探测（`SHOW`、`DESCRIBE`、`information_schema`、`system.jdbc`）跳过表权限与占位；业务表 SQL 按引擎解析（Trino 内置，非 Trino 调 `uqp-sql-parser`）并逐表校验权限。
3. **定资源组与按引擎选路**：分析入口的 Trino / Spark / 直连 DB 三类查询均先在本租户「分组规则」（`uqp_rg_rule`）中按优先级匹配确定「资源组」（未命中则落入默认资源组），再按数据源引擎选择目标：
   - **直连 DB**：按数据源自身绑定的分析入口 DB Proxy 转发（不经过外部动态路由）；
   - **Spark**：按当前资源组的 `spark_pool`（Spark Engine）经关联 Spark Proxy 转发（不经过外部动态路由）；
   - **Trino**：先取当前资源组的 `trino_group`（Trino 路由组）作为静态基线，再经 `TrinoRoutingPolicyAdapter` 复用上游 `RoutingGroupSelector`（Trino 路由策略）：
     - 支持 `OFF`（关闭/纯静态）、`SHADOW`（影子对比，异步旁路评估与差异指标/审计，不改实际路由）、`CANARY`（灰度切流，按稳定哈希百分比生效）、`ACTIVE`（全量启用）；策略由配置库 `uqp_trino_routing_policy` 每 10 秒热更新。
     - 调用上游选择器前剥离 `Authorization`、`Cookie`、`Proxy-Authorization`、`X-Forwarded-*` 及客户端伪造 `X-Uqp-*`/`X-Trino-*` 头，注入验真上下文（`X-Uqp-Tenant`、`X-Uqp-Resource-Group`、`X-Uqp-Workload`、`X-Uqp-Vip-Tier`、`X-Uqp-Allowed-Routing-Groups`、`X-Uqp-Data-Source`）。
     - 返回后强制执行安全护栏：目标 Trino 路由组必须属于租户允许清单；`X-Trino-Session` 仅允许收紧单查询上限；禁止注入 `uqp.*` 保留标签；超时或异常自动 Fail-Safe 回退静态 Trino 路由组。
     - 目标 Trino 路由组内启用上游 `QueryCountBasedRouterProvider`，按各实例运行/排队查询数动态选择负载最低的健康 Trino Engine。
4. **Redis 分层限额与并发占位**：业务表与非平凡计算查询按资源组按引擎并发（`trino`/`spark`/`db`）→ 1d/7d 用量（Trino/Spark）→ 租户配额（含临时额外并发，先扣全租户共享名额，满额时具名专属名额可用）→ Spark Engine 并发上限逐层原子校验，耗尽返回 `429`。

### 4.2 零拷贝翻页、热路径缓存与 Proxy 组粘滞寻址
- **零拷贝流头窥探**：翻页 `GET /v1/statement` 使用虚拟线程与 32KB 流式透传，仅窥探流头 ≤ 4KB 判断 `nextUri`，识别终态或 `DELETE` 取消即当场释放 Redis 占位；续租按 55 秒去重节流。
- **转发热路径零冗余设计**：
  - **SQL 零重复编解码与解析**：`MultiReadHttpServletRequest` 直接向拦截器提供已解码 SQL 字符串，提交响应 JSON 单次解析并共享 `queryId`；非 Trino 查询经词法预检直接跳过 Trino ANTLR4 解析；Trino（分析/在线双入口）与外置解析器均内置 100,000 条有界解析缓存并复用单次计算的 `SHA-256`。
  - **鉴权与网段热缓存**：网关服务账号 JWT 预建 `JWTVerifier` 并缓存已验签结果（仍实时核验公钥轮换、过期窗口、吊销表与网段）；Adapter 侧同步缓存转发 JWT 验签结果；CIDR 匹配缓存为不可变字节掩码；分页路径用无正则单遍扫描提取 `queryId`。
  - **配置快照预索引**：`ResourceGroupMatcher` 按快照引用预索引租户规则（含预解析时间窗）、默认资源组与临时提额；在线网关按快照引用缓存单 Trino 协调器检查；`TrinoRoutingPolicyAdapter` 在 `OFF` 态零拷贝跳过上下文构造。
- **Proxy 组纯 `bootId` 粘滞路由（零 Redis）**：Spark Proxy 与 DB Proxy 签发 `yyyyMMdd_HHmmss_nnnnn_uqpa<boot32hex><nonce32hex>z<groupSlug>z`，网关凭 `bootId + groupSlug` 通过 Headless DNS 与 `/livez` 定位原实例；对新扩容 `bootId` 保留 8 秒 DNS 传播宽限期（返回可重试 `503`），避免 `maxSurge` 滚动发布误判 `410`。

## 5 租户治理、配额与审批闭环

- **租户可见性隔离**：`public` 租户由平台管理员独占管理，非平台管理员不可见、不可选、不可指派管理员。
- **默认资源组只读与租户内上限**：租户管理员只能查看本租户总配额与默认资源组，修改默认资源组由后端返回 `403 PLATFORM_ADMIN_ONLY`；资源组临时提额硬校验不得超过租户配额与默认资源组上限。
- **审批闭环**：租户管理员通过 `/api/v1/approvals` 发起 `TENANT_QUOTA`（租户配额调整）、`TENANT_EXTRA_CONCURRENCY`（临时额外并发）、`RESOURCE_ISOLATION`（隔离等级调整）、`RESOURCE_SCALE`（资源池扩容）申请；平台管理员批准时，`TENANT_QUOTA`、`TENANT_EXTRA_CONCURRENCY` 及已登记 Spark Engine 的 `RESOURCE_SCALE` 自动生效并写审计；`RESOURCE_ISOLATION`（目标为 `DEDICATED`）与其余资源池扩容进入 `DELIVERY_PENDING`，由运维经 Helm / GitOps 交付后在控制台确认交付（独占网关同步写入 `uqp_tenant_gateway` 立即生效双向门禁，完整对照见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状)）。

## 6 故障处理与降级

| 故障对象 | 影响范围 | 处理与恢复 |
| --- | --- | --- |
| 外部 Trino 路由服务超时/不可用 | 无感知（受控于 `timeoutMs`，默认 150ms） | `TrinoRoutingPolicyAdapter` 自动 Fail-Safe 回退静态 Trino 路由组并记录审计 |
| `uqp-console` 宕机 | 暂停新增/修改配置与审批；新起在线网关首次拉快照受阻 | 已运行分析网关（保留内存快照）、在线网关（保留本地缓存）、Proxy 组与 Trino Engine 照常服务 |
| 自建 Redis Sentinel（`uqp-redis`）故障 | 仅影响主查询网关并发占位与 1d/7d 限流（所有 Proxy 组与可选在线网关**零影响**） | 单节点或主节点故障由 3 Sentinel 自动切主（开启 `WAIT 1` 副本确认可拦截少数派脑裂）；切主/不可用期间已启用租户临时额外并发的引擎返 503，其余按降级策略处理，已提交 Proxy 组查询正常翻页；极端三节点全失可从 Kafka 7 日窗口回放重建（见 [redis-sentinel-production.md](redis-sentinel-production.md)） |
| 公共 Kafka 故障 | 审计与计量落库延迟（不影响实时查询与占位释放） | 生产端短时缓冲，恢复后 `uqp-usage-meter` 幂等补齐 |
| Proxy 组单 Pod 退出 | 该 Pod 持有的在途游标与末页丢失 | 网关确认原 `bootId` 消失后返回 `410 ADAPTER_OWNER_GONE`，客户端按幂等性决定是否重提 |
| `uqp-sql-parser` 故障 | 仅非 Trino 分析查询返回 503（Trino 与在线入口零影响） | 多副本自动恢复 |

## 7 `trino-gateway` 扩展点与企业边界 SPI

在 `trino-gateway/gateway-ha` 中保持极简代理扩展点（无库启动、`ProxyRequestAuthenticator`、`ProxyRequestInterceptor`、`ProxyRequestHandler` 零拷贝 4KB 流头窥探），并**直接复用上游原生 `RoutingGroupSelector` 与 `QueryCountBasedRouterProvider`**。对外企业边界收敛为 4 个 SPI 与 Proxy 内部（`uqp-adapter`）引擎驱动接口：

| SPI / 扩展点 | 默认实现 | 可扩展 / 替换为 |
| --- | --- | --- |
| `TokenAuthenticator` | 个人 SSO 映射 + Console 服务账号 JWT | 企业其他 SSO / IAM |
| `AccessAuthorizer` | 企业 HR 组织 + 权限中心表级角色 | ABAC / Ranger / OPA |
| `DataSourceCatalog` | Console `cid` 目录与 AES-256-GCM 凭据 | 企业资产平台 + KMS / Vault |
| `AuditPublisher` | Kafka 异步审计主题 | 企业统一审计总线 |
| `RoutingGroupSelector` / `RoutingManager`（上游原生） | 静态资源组路由 + `QueryCountBasedRouter` | 上游 `FILE` MVEL、`EXTERNAL` 智能路由服务或自定义 Guice 绑定（经 `TrinoRoutingPolicyAdapter` 护栏） |
| `QueryEngineDriver`（Proxy 内部，`uqp-adapter`） | Spark Connect、JDBC（MySQL/CK/Doris） | 其他 SQL 引擎驱动 |
