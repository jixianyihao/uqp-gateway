# UQP 生产部署与企业接入

生产部署包括两个 Helm release：UQP 应用和 Redis Sentinel（1 主 2 副本、3 个 Sentinel）。PostgreSQL、Kafka、企业身份服务和查询引擎使用现场提供的端点、凭据与权限。Console 负责管理配置，Kubernetes 资源由 Helm 或 GitOps 发布。

| 工作 | 执行入口 |
|---|---|
| 准备环境 | [外部资源交接](#1-申请资源与分工) · [配置与凭据](#配置输入) · [网络放行](#网络与缓存) |
| 初装或更新 | [Redis 建主与恢复](../../../docs/redis-sentinel-production.md) · [UQP Helm 发布](#helm-发布) · [离线交付包](#构建并移交发行包) |
| 接入租户 | [初始化拓扑](#首次接入的元数据) · [企业身份与权限](#4-企业身份权限中心与工号集成) · [Spark Connect](#external-spark) · [独占网关](#按租户部署独占网关分析入口--在线入口) |
| 验收与维护 | [五引擎查询](#五种引擎的端到端验收) · [Redis 切主验收](#redis-切主后的业务验收) · [上线清单](#上线前放量验收) · [监控与排障](#7-容量基线监控告警与排障速查) |

<a id="0-生产拓扑与上线阶段"></a>
<a id="01-生产运行拓扑"></a>
<a id="1-申请资源与分工"></a>

## 资源交接与生产拓扑

| 负责团队 | 上线前必须交付 | 使用组件 |
| --- | --- | --- |
| **K8s 平台** | 已有集群的应用命名空间，3 台不同的可调度节点（Redis 每实例预留 `32Gi`，另计 Sentinel 和系统开销），支持 NetworkPolicy 的 CNI、DNS、镜像仓库拉取凭据、入口与监控接入 | UQP 工作负载、自建 Redis |
| **公共 PostgreSQL** | 独立 UQP 配置库（或专用 schema + owner 角色）、发布连接、备份恢复策略；另提供 Trino 原生资源组库连接（承载 Trino Engine 保护上限） | `uqp-gateway`、`uqp-console` |
| **UQP 自建 Redis Sentinel** | UQP 团队在同命名空间部署 1 主 2 从 + 3 Sentinel，零 PVC。同集群默认使用 `redis://` 和独立 ACL 账号，启用 `noeviction`、`WAIT 1` 副本确认。跨集群使用 `rediss://`。[自建 Chart](../examples/redis-sentinel) · [部署与恢复](../../../docs/redis-sentinel-production.md) | 分析网关（含租户专属分析网关）、`uqp-usage-meter` |
| **公共 Kafka** | Broker 列表、TLS/SASL 凭据、3 个审计主题（`uqp-audit-gateway` / `uqp-audit-trino` / `uqp-audit-adapter`）、可选 Spark CPU 主题、独立消费组与最小 ACL | 网关/Proxy/Trino 生产；Meter/Archive 消费 |
| **企业身份与权限** | SSO introspection 地址与 audience、HR 组织路径接口、账号数据角色与批量表授权接口、联调工号及正反例授权样本 | `uqp-gateway`、`uqp-console` |
| **Trino 与业务数据库** | Trino 协调器地址、网关验签和完成事件对接。MySQL、Doris、ClickHouse 提供连接地址、按用途授权的查询账号与联调用表 | Trino 路由组、DB Proxy |
| **Spark 服务方** | 已有 Spark Connect 池的地址、认证令牌、可用 catalog/schema/表和租户归属。服务方提供端点连通条件、维护窗口及现场并发额度 | Spark Proxy |
| **数仓与对象存储** | 使用 Iceberg 数据源时由引擎方提供已可查询的表。启用 UQP 历史归档时另提供已有 HMS 地址、对象存储 endpoint、bucket/prefix、归档表和 checkpoint 的读写权限 | 查询引擎、可选 UQP 归档作业 |

<a id="03-基础工作负载与端口探针总表"></a>

### 工作负载、端口与依赖

基础 Chart 部署 8 个 Deployment，每个默认 2 个副本。按租户增加的独占网关单独计数。在线网关和在线 DB Proxy 随 Chart 启动，现场按需开放业务流量。

| 工作负载 | 镜像键 | 业务端口 | 指标端口 | 就绪探针 | 主要依赖 |
| --- | --- | --- | --- | --- | --- |
| `uqp-gateway` | `uqp-gateway` | HTTPS `8443` | HTTP `9404` (`/metrics`) | HTTPS `/uqp/readyz` | PG、Redis、Kafka、Parser、Trino、分析 DB/Spark Proxy、企业 SSO/HR/AuthZ |
| `uqp-console` | `uqp-console` | HTTPS `8443` | HTTPS `8443` (`/metrics`) | HTTPS `/readyz` | 分析网关、PG、Trino 原生资源组库、企业 SSO/HR/AuthZ |
| `uqp-db-adapter-analytic` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Console 凭据、Kafka、业务库及可选收据入口 |
| `uqp-spark-adapter` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Spark Connect、Kafka 及可选收据入口 |
| `uqp-sql-parser` | `uqp-sql-parser` | HTTP `8090` | — | HTTP `/readyz` | 无外部状态（纯 CPU 解析） |
| `uqp-usage-meter` | `uqp-usage-meter` | HTTP `8081` | HTTP `8081` (`/metrics`) | HTTP `/readyz` | Kafka（消费组）、Redis |
| `uqp-gateway-serving` | `uqp-gateway` | HTTPS `8443` | HTTP `9404` (`/metrics`) | HTTPS `/uqp/readyz` | **零 PG、零 Redis**；拉 Console 快照、转发至 Trino 或在线 DB Proxy、发 Kafka |
| `uqp-db-adapter-serving` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Console 只读凭据、Kafka、只读业务库及可选收据入口 |

<a id="3-基础设施与配置凭据清单"></a>

## 配置输入

在目标命名空间预先提供以下对象。Pod 用显式 key 引用读取所需配置。变更环境变量、网关静态配置或 Kafka 客户端属性后，发布平台应滚动更新相应工作负载。

<a id="32-uqp-production-settings-configmap-全量字段"></a>

### ConfigMap 与 Secret

在目标命名空间预建 ConfigMap `uqp-production-settings`。以下值为示例，各地址与客户端传输参数按现场端点填写。

| Key | 必填 | 示例值 | 消费组件 |
| --- | --- | --- | --- |
| `UQP_DB_URL` | 是 | `jdbc:postgresql://pg.corp.internal:5432/uqp_prod?sslmode=verify-full&sslrootcert=/etc/uqp/ca/ca.crt` | `uqp-gateway`、`uqp-console` |
| `UQP_DB_USER` | 是 | `uqp_app` | `uqp-gateway`、`uqp-console` |
| `UQP_SSO_INTROSPECT_URL` | 是 | `https://sso.corp.internal/oauth2/introspect` | `uqp-gateway`、`uqp-console` |
| `UQP_SSO_AUDIENCE` | 是 | `uqp-gateway` | `uqp-gateway`、`uqp-console` |
| `UQP_HR_URL` | 是 | `https://hr-api.corp.internal` | `uqp-gateway`、`uqp-console` |
| `UQP_AUTHZ_URL` | 是 | `https://authz.corp.internal` | `uqp-gateway`、`uqp-console` |
| `UQP_CONSOLE_ADMINS` | 是 | `100001,100002`（逗号分隔平台管理员工号/账号） | `uqp-console` |
| `UQP_CONSOLE_SIGN_KID` | 是 | `console-k1`（对应私钥文件 `console-k1.key`） | `uqp-console` |
| `UQP_FORWARD_SIGN_KID` | 是 | `gw-k1`（对应私钥文件 `gw-k1.key`） | `uqp-gateway`、`uqp-gateway-serving` |
| `UQP_DEFAULT_TRINO_DATASOURCE` | 是 | `10`（默认 Trino 数据源 CID） | `uqp-gateway` |
| `UQP_USAGE_DAY_OFFSET` | 是 | `+08:00`（网关/Console/Meter 保持一致） | `uqp-gateway`、`uqp-console`、`uqp-usage-meter` |
| `UQP_KAFKA_BOOTSTRAP_SERVERS` | 是 | `kafka-1.corp.internal:9093,kafka-2.corp.internal:9093` | 网关、Proxy 组、Meter |
| `UQP_KAFKA_GROUP_ID` | 是 | `uqp-usage-meter-prod`（每套环境独立） | `uqp-usage-meter` |
| `DB_ANALYTIC_GROUP_NAME` / `DB_ANALYTIC_GROUP_SLUG` | 是 | `db-analytic-g1` / `dbag1`（小写字母数字，全局唯一） | `uqp-db-adapter-analytic` |
| `DB_SERVING_GROUP_NAME` / `DB_SERVING_GROUP_SLUG` | 是 | `db-serving-g1` / `dbsg1` | `uqp-db-adapter-serving` |
| `SPARK_GROUP_NAME` / `SPARK_GROUP_SLUG` | 是 | `spark-pool-a` / `spka` | `uqp-spark-adapter` |
| `UQP_SPARK_CONNECT_URL` | 是 | `sc://spark-pool-a.uqp-spark.svc.cluster.local:443/;use_ssl=true` | `uqp-spark-adapter` |
| `UQP_SPARK_CA_FILE` | 可选 | `/etc/uqp/ca/ca.crt`（私有 CA 时设置） | `uqp-spark-adapter` |

各 Proxy 组的名称与 slug 必须与配置库一致。为 PostgreSQL JDBC 连接配置现场要求的超时与证书校验。Spark 使用 TLS 可在 URL 中指定 `;use_ssl=true`；提供 `UQP_SPARK_CA_FILE` 也会启用 TLS，客户端信任该 PEM 中的 CA。更新 CA 后排空并滚动重启 Spark Proxy。

<a id="33-全部-k8s-secret-与信任包清单"></a>

| 对象名（同命名空间） | 类型 | 必填 Key / 文件 | 消费组件 | 生成与安全要求 |
| --- | --- | --- | --- | --- |
| `uqp-ca-bundle` | ConfigMap | `ca.crt` | Console、网关与 Proxy 的相关 HTTPS 客户端 | 私有 CA 由各客户端按配置加载。企业 SSO/HR/AuthZ 使用 JVM 默认信任库；PG 与 Spark 分别通过 JDBC 参数和 `UQP_SPARK_CA_FILE` 指定。 |
| `redis-sentinel-auth`、`uqp-redis-secret`、可选 `uqp-redis-ca` | 前两项为 Secret，第三项为 ConfigMap | [现场凭据表](../../../docs/redis-sentinel-production.md#准备资源和凭据) | Redis、分析网关与 Meter | Redis 与 UQP 分别在各自命名空间预建。 |
| `uqp-postgres-secret` | Secret | `password` | `uqp-gateway`、`uqp-console` | UQP 配置库应用角色密码 |
| `uqp-console-trino-rg` | Secret | `url`, `user`, `password` | `uqp-console` | Trino 原生资源组库连接（承载 Trino Engine 保护上限） |
| `uqp-gateway-tls` | Secret | `server.pem`（证书链+私钥合并 PEM） | `uqp-gateway`、`uqp-gateway-serving` | SAN 含对外域名及 `uqp-gateway.<ns>.svc` / `uqp-gateway-serving.<ns>.svc` |
| `uqp-console-tls` | Secret | `tls.crt`, `tls.key` | `uqp-console` | SAN 含管理域名及 `uqp-console.<ns>.svc` |
| `uqp-forward-sign-private` | Secret | `<forward-kid>.key`（RSA-2048 私钥） | 仅两类网关 | 签发 5 分钟后端转发 JWT；严禁挂给 Proxy 或 Console |
| `uqp-forward-sign-public` | Secret | `<forward-kid>.pem`（可存多版） | 3 个 Proxy 组（及外部 Trino） | 网关转发验签公钥；轮换期保留新旧公钥 |
| `uqp-console-sign-private` | Secret | `<console-kid>.key`（RSA-2048 私钥） | 仅 `uqp-console` | 签发服务账号 JWT |
| `uqp-console-sign-public` | Secret | `<console-kid>.pem`（可存多版） | 两类网关 | 校验服务账号 JWT |
| `uqp-console-master-key` | Secret | `active-version`（正整数，如 `1`）, `v1.key` | 仅 `uqp-console` | Base64 编码 32 字节 AES-256-GCM 主密钥，**必须异地加密备份** |
| `uqp-serving-hmac` | Secret | `key`（≥32 字节随机串） | 仅 `uqp-gateway-serving` | 在线入口 JSON 异步句柄签名密钥 |
| `uqp-scs-token` | Secret | `token` | `uqp-spark-adapter` | 由外部 Spark 服务方提供该池接受的 Connect 令牌 |
| `uqp-internal-tokens` | Secret | `serving`, `adapter`（独占 DB Proxy 追加 `adapter-<poolName>`） | Console 校验；在线网关挂 `serving`；DB Proxy 挂 `adapter` 或专属 key | 至少 32 字节随机令牌；独占池令牌隔离见 [concepts.md §9](../../../docs/concepts.md#9-已生效-vs-仅声明诚实现状) |
| `uqp-kafka-gateway` / `-adapter` / `-meter` | Secret（3 个） | `client.properties` + truststore/keystore | 对应三类组件，挂载 `/etc/uqp/kafka` | 按角色隔离生产/消费 ACL，不共享高权 Kafka 账号 |

```bash
# 快速生成 RSA 签名密钥对与 32 字节 AES 主密钥示例（在安全堡垒机执行）
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out gw-k1.key
openssl rsa -in gw-k1.key -pubout -out gw-k1.pem
openssl rand -base64 32 > v1.key
```

<a id="34-公共-postgresql-最小权限规范"></a>

### PostgreSQL 权限

- **UQP 配置库**：推荐独立库或专用 schema + owner 角色。分析网关使用 `flyway_schema_history`，Console 使用 `uqp_schema_history`，首次安装与升级由启动进程自动执行迁移（免授 `SUPERUSER` 或跨库权限）。发布机执行拓扑初始化的角色需 `TEMP` 及 `uqp_spark_pool`、`uqp_adapter_group` 的读/插/锁权限。
- **Trino 原生资源组库**（`uqp-console-trino-rg`）：授权目标 schema 元数据可见、`resource_groups` / `selectors` 表读写行锁、主键序列及 advisory lock。
- **上线前对应用账号和发布账号均执行核对**（确保落入同一库与 schema）：

```sql
SELECT current_database(), current_schema(), current_user;
```

<a id="36-公共-kafka-主题与-acl-矩阵"></a>

### Kafka 主题与 ACL

| 主题名 | 建议保留期 | 生产者（WRITE） | 消费者（READ + DESCRIBE） |
| --- | --- | --- | --- |
| `uqp-audit-gateway` | ≥ 7 天 | `uqp-gateway`、`uqp-gateway-serving` | 按需授权审计读取方 |
| `uqp-audit-trino` | ≥ 7 天 | Trino Engine 完成事件 listener | `uqp-usage-meter`、`uqp-usage-archive` |
| `uqp-audit-adapter` | ≥ 7 天 | 三个 Proxy 组 | `uqp-usage-meter`、`uqp-usage-archive` |
| `uqp-spark-stage-cpu`（可选） | ≥ 7 天 | 租户 Spark Driver listener | `uqp-usage-archive` |

外部 Trino 需向完成主题发送约定格式的事件。Meter 和归档默认读取 Trino、Adapter 的完成主题。Kafka 安全设置由角色对应的 `client.properties` 提供，网关读取 `uqp.kafka.client-config-file`，Adapter 和 Meter 读取 `UQP_KAFKA_CLIENT_CONFIG_FILE`。

<a id="31-命名空间标签networkpolicy-入站边界"></a>

## 网络与缓存

NetworkPolicy 依赖集群 CNI。仅向运维管控的命名空间授予以下标签。同一目标已有的宽泛入站策略也应一并检查；对外代理部署在获授权的命名空间，UQP Service 使用 ClusterIP。

| 命名空间标签 | 放行目标 Service 与端口 | 典型调用方命名空间 |
| --- | --- | --- |
| `uqp.io/analytic-client=true` | `uqp-gateway:8443` | 入口网关 / Ingress、调度平台、BI / Agent 命名空间 |
| `uqp.io/serving-client=true` | `uqp-gateway-serving:8443` | 在线业务入口 / API 网关命名空间 |
| `uqp.io/console-client=true` | `uqp-console:8443` | 内部管理入口 / 跳板机命名空间 |
| `uqp.io/monitoring-client=true` | 网关 `9404`、Console `8443`、Adapter `8090`、Meter `8081` | Prometheus 监控命名空间 |

```bash
kubectl --context "$CTX" label ns ingress-analytic uqp.io/analytic-client=true
kubectl --context "$CTX" label ns ingress-serving  uqp.io/serving-client=true
kubectl --context "$CTX" label ns monitoring       uqp.io/monitoring-client=true
```

主查询网关（`uqp-gateway`）可访问 SQL 解析器、DB Proxy、Spark Proxy 与同命名空间自建 Redis Sentinel（6379/26379）；在线网关（若启用）可访问在线入口 DB Proxy。DB Proxy、可选在线网关和已授权的管理客户端可连接 Console。应用清单限定入站来源；外部 PostgreSQL、Kafka、Spark、Trino、企业服务、自建 Redis Sentinel 节点间与 DNS 的出站放行由环境网络策略负责。

每个在线网关（`uqp-gateway-serving`）Pod 独享一个 64 MiB `emptyDir`，同一 Pod 内进程重启可复用最近一次快照。新 Pod 首次启动依赖 Console 返回有效快照。运行中的实例可继续使用已加载的快照，Pod 替换后需要重新拉取。

Console 返回 304 时只刷新运行中实例的快照年龄。进程离线重启后，快照年龄从最后一次完整写入缓存时算起。磁盘写入失败时，网关立即使用本次有效配置，下一轮不带 `If-None-Match` 重试下载完整快照。

已启用在线入口 JSON 异步接口的部署，升级前须先排空使用旧查询号和游标的请求。新版签名绑定提交查询的服务账号，同一账号更换 JWT 后仍可继续取页或取消。

每个 Adapter 实例按待取行和可重取的最近一页估算 JSON 字节数。初始门槛为 JVM 最大堆的 1/8，可在对应 Deployment 的 Adapter 容器环境变量 `UQP_RESULT_CACHE_MAX_BYTES` 中设置正整数字节数。查看 `/readyz` 的 `cachedResultBytes` 和 `resultCacheMaxBytes` 可核对占用和门槛。达到门槛时，新提交返回 HTTP 429 和 `Retry-After`，已有查询仍可取页、发心跳或取消。已接纳查询可以继续产生结果，JVM 对象、驱动和在途响应也会占用额外内存，Pod 内存预算应按实测留出余量。

<a id="02-上线八步流水线"></a>
<a id="5-helm-生产部署与独占网关"></a>

## Helm 发布

从本目录使用 [UQP Chart](chart) 将 8 个 Deployment 装进已有命名空间。默认每个工作负载 2 个副本。三个 Proxy 组（`uqp-db-adapter-analytic`、`uqp-db-adapter-serving`、`uqp-spark-adapter`）各有一个 Headless Service，供网关发现各组实例。每个命名空间部署一份 UQP release。发布前由运维团队准备好[配置、证书和凭据](#配置输入)，将私库拉取权限交给工作负载，并为实际入口和监控设置[允许访问的命名空间标签](#网络与缓存)。

### 准备 Redis 和现场配置

Redis 服务端和 UQP 是两个独立的 Helm release。首次部署先按 [Redis Sentinel 运行手册](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)安装 Redis。使用服务端的生产 values，将 `image` 设为节点能拉取的内网 Redis 镜像。新建空库时，确认三个 Sentinel 都指向 0 号 Pod 后再授权首次建主，随后运行 `check.py`，应得到 `full_redundancy=true`。从固定地址 Redis 迁移时，按[迁移与对账流程](../../../docs/redis-sentinel-production.md#全新上线和从现有-redis-切换)冻结、排空和对账；执行其中的 UQP 发布步骤时，使用本页已经包含 Sentinel 配置的完整 values。

对 UQP，在发布目录维护一份完整的现场文件 `release.yaml`。下面以命名空间 `uqp-prod`、Redis 发布名 `uqp-redis` 为例，使用同集群明文 Redis。按现场填写三条 Sentinel 域名和五个已发布镜像的实际 digest。使用私库凭据时，`imagePullSecrets` 填 Secret 名称字符串。已有环境应在原有完整 values 上合入这些字段，保留副本、资源、路由、监控等现场设置。

```yaml
namespace: uqp-prod
imagePullSecrets: [corp-registry-cred]
images:
  uqp-gateway: registry.corp.internal/uqp/uqp-gateway@sha256:<digest>
  uqp-console: registry.corp.internal/uqp/uqp-console@sha256:<digest>
  uqp-adapter: registry.corp.internal/uqp/uqp-adapter@sha256:<digest>
  uqp-sql-parser: registry.corp.internal/uqp/uqp-sql-parser@sha256:<digest>
  uqp-usage-meter: registry.corp.internal/uqp/uqp-usage-meter@sha256:<digest>
redisRequireReplicaAck: true
redisSentinel:
  masterName: mymaster
  nodes:
    - uqp-redis-0.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-1.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-2.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
```

应用 Secret 中的 `uri` 默认使用 `redis://` 和数据账号 `uqp-quota`。分析网关和 Meter 用独立的 `uqp-discovery` 账号向 Sentinel 发现当前主库。启用 `redisRequireReplicaAck` 后，网关放行需要占位的查询前、Meter 提交已计量事件的 Kafka 位点前，写入均须取得至少一个 Redis 副本确认。[配置输入](#配置输入)

跨集群或现场启用 Redis TLS 时，服务端设置 `tls.enabled: true` 并提供证书，应用 Secret 的 `uri` 使用 `rediss://`，同一份 `release.yaml` 设置 `redisSentinel.caConfigMap: uqp-redis-ca`。两客户端须能解析三个 Pod 的通告域名并连接每个 Pod 的 6379 和 26379，证书须覆盖这些域名。ACL 和副本确认配置沿用上例。[凭据与 TLS 约定](../../../docs/redis-sentinel-production.md#准备资源和凭据)

### 同一份 values 验证、安装和升级

源码发布在本手册所在目录执行，离线发布在已核验的交付包根目录执行。将现场 `UQP_VALUES` 设为完整配置的绝对路径（默认当前目录的 `release.yaml`）。首次安装期间保持对外业务入口关闭。升级前保留上一版现场配置和 Helm revision，确认应用兼容当前 PG 迁移，排空将被替换的 Adapter。每次发布都对本次完整文件依次执行下列命令；`CTX` 是目标集群 context，`NS` 与文件中的 `namespace` 一致。

```bash
set -euo pipefail
: "${CTX:?目标集群 context}" "${NS:?目标命名空间}"
UQP_VALUES="${UQP_VALUES:-$PWD/release.yaml}"
if [[ -d ./chart ]]; then APP_CHART=./chart; else APP_CHART=./uqp-0.3.0.tgz; fi
helm lint "$APP_CHART" --strict -n "$NS" -f "$UQP_VALUES"
helm template uqp "$APP_CHART" -n "$NS" -f "$UQP_VALUES" |
  kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -
helm upgrade --install uqp "$APP_CHART" --kube-context "$CTX" -n "$NS" \
  -f "$UQP_VALUES" --wait --timeout 40m
```

发布后核对分析网关和 Meter 的 Deployment。若启用了租户专属分析网关，把对应的 `uqp-gateway-<name>` 也加入下方命令。每一行都应显示现场的 `masterName` 和三条 Sentinel 地址。仅轮换了外部 Secret 等环境变量来源时，已有进程仍持有旧值，应在维护窗口滚动重启这些 Deployment，等新 Pod 就绪后验收。

```bash
kubectl --context "$CTX" -n "$NS" get deployment uqp-gateway uqp-usage-meter \
  -o 'custom-columns=APP:.metadata.name,MASTER:.spec.template.spec.containers[0].env[?(@.name=="UQP_REDIS_SENTINEL_MASTER")].value,NODES:.spec.template.spec.containers[0].env[?(@.name=="UQP_REDIS_SENTINEL_NODES")].value'
```

首次安装待 Console 完成迁移后，执行[拓扑初始化](#首次接入的元数据)，登记测试租户、凭据和数据源。开放业务流量前，先允许测试账号访问分析网关，运行[五引擎探针](#五种引擎的端到端验收)并完成[切主验收](#redis-切主后的业务验收)。

| 现场配置 | Helm values |
|---|---|
| 副本、容器资源与 JVM | `replicas.<工作负载名>`、`resources.<工作负载名>.requests` / `limits` 与 `jvmOptions.<JVM 工作负载名>`。副本数至少为 1；2 个及以上副本生成 PDB。生产默认按固定堆比例（`InitialRAMPercentage=MaxRAMPercentage`，Guaranteed 内存）配置。 |
| 私有仓库和上游代理 | `imagePullSecrets` 填同命名空间的 Secret 名称列表。`trustedProxyCidrs.analytic` 和 `.serving` 各自只填实际可信代理网段。 |
| 在线快照 PVC | 在共享 RWX 存储上可设置 `servingSnapshotCache.enabled: true`、`storageClassName`、`accessModes: [ReadWriteMany]` 和 `size: 64Mi`。已有 PVC 用 `existingClaim`。 |
| Prometheus | 集群具备 Prometheus Operator CRD 后可启用 `monitoring.podMonitor.enabled` 和 `monitoring.prometheusRule.enabled`。私有 CA 使用 `monitoring.podMonitor.consoleTls.caConfigMap` 与 `caConfigMapKey`，采集标签和周期分别由 `monitoring.labels` 和 `interval` 指定。[告警及处置](#72-内置-prometheus-告警规则速查) |
| 租户专属网关 | 向同一份 values 添加 `dedicatedGateways`，并在 Console 登记交付。[资源、网段和配置示例](#按租户部署独占网关分析入口--在线入口) |
| 历史用量 | 默认关闭。设置 `archive.enabled: true` 和 `archive.image` 的完整 digest，启用 UQP 归档 CronJob。默认每五分钟消费公共 Kafka，批量提交 Iceberg；归档使用独立的持久 checkpoint。 |
| 可选的 Spark executor CPU | 在已启用的归档作业上设置 `archive.stageCPU.enabled: true`。租户 Driver 启用 listener，归档设置中提供 `UQP_STAGE_CPU_TABLE` 及独立的 `UQP_STAGE_CPU_CHECKPOINT`。[Driver 和归档接入](../usage-archive/README.md#spark-connect-在线-stage-cpu) |

例如，已有 RWX 存储与 Prometheus Operator 的环境，可把下列选项合入同一份现场 `release.yaml`，存储类名、CA 与监控标签按环境填写。

```yaml
servingSnapshotCache:
  enabled: true
  storageClassName: corp-rwx-storage
  accessModes: [ReadWriteMany]
  size: 64Mi
monitoring:
  podMonitor:
    enabled: true
    consoleTls:
      caConfigMap: uqp-ca-bundle
      caConfigMapKey: ca.crt
  prometheusRule:
    enabled: true
  interval: 30s
  labels:
    release: kube-prometheus-stack
```

归档默认引用已有的 ConfigMap `uqp-usage-archive-settings` 和 Secret `uqp-usage-archive-config`、`uqp-usage-archive-s3`。ConfigMap 提供 `ARCHIVE_SOURCE_ID`、`ARCHIVE_TABLE`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`。两个 Secret 分别提供 Spark/Kafka 客户端配置和 S3 凭据。归档表和 checkpoint 使用环境自己的 HMS 与 S3。[归档镜像、权限与存储设置](../usage-archive/README.md)

从曾同时消费 Kafka 和 S3 收据的旧 CronJob 切换时，先停止新增收据，让旧作业处理完积压，暂停调度并等活动 Job 退出。保留旧 checkpoint，在原 `ARCHIVE_SOURCE_ID` 和历史表上为 Kafka 单源任务分配新的 `ARCHIVE_CHECKPOINT`。新作业从 Kafka 仍保留的记录重放，Iceberg 按查询键去重；切换前核对主题保留期覆盖尚未归档的记录。沿用旧双源 checkpoint 会触发来源校验并使作业退出。使用引擎原生指标补录的部署可继续在归档 ConfigMap 指定 `UQP_ARCHIVE_PROFILE_PLAN`。

回滚前通过 history 选取已验收的 revision，确认它使用当前 Redis 接入方式。外部 Secret、Redis 数据、PG 迁移与 Kafka 位点由相应恢复流程管理。

```bash
helm history uqp --kube-context "$CTX" -n "$NS"
# 需要回退时，将 REV 设为已验收的 revision
helm rollback uqp "${REV:?已验收的 revision}" --kube-context "$CTX" -n "$NS" --wait --timeout 40m
```

维护方修改源码中的基础对象后，在本手册所在目录执行 `python chart/generate_core.py` 更新随包对象。

已通过 kubectl 或 GitOps 管理同名资源的环境，应先确定由哪个工具负责发布。迁移演练可在独立命名空间部署，使用隔离的配置库、Redis、Kafka 主题和归档 checkpoint 验证。生产切换前排空旧查询，保留可回退的入口和路由。采用 Argo CD 渲染 Chart 的环境，通过 Git 回退 values 和 Chart 版本、由 Argo CD 同步。现有清单发布流程见[离线渲染](#离线渲染)。

### Redis 切主后的业务验收

在预发或安排好的维护窗口，用同一分析入口、测试账号和已启用并发配额的资源组贯穿演练。普通 Sentinel 切主沿用原 Meter 消费组。准备好 CLI 的令牌、CA 和分析入口 `BD_CLI_SERVER`，将 `TRINO_CATALOG` 和 `PROBE_SQL` 设为该账号有权访问的 Trino 目录和业务表只读查询。管理终端使用 [Redis 手册](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)中的 `REDIS_CTX`、`REDIS_NS`、`REDIS_RELEASE` 和 `scli`、`rcli`。同集群按 UQP 的 context 和命名空间初始化；跨集群演练时指向实际 Redis 集群。

1. **记录基线。** 使用 Redis 手册已初始化的 `CHECK` 路径，运行 `python3 "$CHECK" --context "$REDIS_CTX" --namespace "$REDIS_NS" --release "$REDIS_RELEASE"`（自定义集群域时加 `--cluster-domain`），确认 `full_redundancy=true`，记下 `role=master` 的 Pod。先在当前主库上按步骤 3、4 跑通同一条查询，确认结果符合预期、CPU 用量至少 1 毫秒，且能查到该次计量。记录分析网关和 Meter 的 Pod UID 和重启次数，演练期间让客户端自行重连。`SELECT 1` 和元数据查询通常会跳过占位。
2. **发起一次计划切主。** 由 Redis 运维在一个健康 Sentinel 上执行一次 `scli "$REDIS_RELEASE-0" SENTINEL FAILOVER mymaster`，记下发起时间。用 `for i in 0 1 2; do scli "$REDIS_RELEASE-$i" SENTINEL GET-MASTER-ADDR-BY-NAME mymaster; done` 查看三个 Sentinel 的结果。待它们返回同一新主且与基线不同，记下新主的 Pod 名 `NEW_PRIMARY`。从发起切换时起按固定间隔串行提交探针，副本确认不足时可能短暂返回 503。
3. **确认网关恢复准入。** 通过分析网关执行 `bd-cli --server "$BD_CLI_SERVER" --agent --catalog "$TRINO_CATALOG" --execute "$PROBE_SQL"`。记录新主选出后提交的、第一笔返回预期结果且摘要无错误的查询，保留成功时间和真实后端 `queryId`。若独立测试组并发上限为 1，可另开终端在首条查询运行时提交第二条，应返回 429；等首条结束并释放占位后再提交，应成功。
4. **确认 Meter 写入并提交。** 在 Kafka 运维端以该 `queryId` 查找 Trino 完成事件。匹配 `metadata.queryId`（若有 `eventPayload` 包装则取其内层），从 `context.clientTags` 取网关追加的最后一个 `uqp.rg=…` 作为 `RG`，并确认 `statistics.cpuTime` 至少为 1 毫秒。记下该记录的主题、分区、offset `N`。用下面的命令在**新主**读取计量标记，再从 Kafka 运维机检查**原 Meter 消费组**。Broker 地址和组名取自该环境的 `uqp-production-settings`。

```bash
# NEW_PRIMARY 为新主 Pod 名；RG 和 QUERY_ID 来自本次探针，REDIS_DB 与应用 uri 一致
rcli "${NEW_PRIMARY:?}" -n "${REDIS_DB:-0}" GET "uqp:metered:{${RG:?}}:${QUERY_ID:?}"
kafka-consumer-groups.sh --bootstrap-server "${UQP_KAFKA_BOOTSTRAP_SERVERS:?}" \
  --command-config "${KAFKA_ADMIN_CLIENT_CONFIG:?}" --group "${UQP_KAFKA_GROUP_ID:?}" --describe
```

通过条件是新主返回 `1`，且该主题、该分区的 `CURRENT-OFFSET` 至少为 `N+1`。对照 Pod UID 和重启次数，确认原网关和 Meter 进程完成了自动重连。分别记录从发起切主到首笔成功准入、到首次同时满足两项计量条件的耗时。最后复跑 `check.py`，确认 `full_redundancy=true`，两个副本均已连上新主并结束全量同步。若查询已成功但计量标记或位点未到，检查 Meter 的 Redis 重试、完成事件和该分区积压，待两条业务链路均通过再放量。

在验证环境同时断开两个副本，确认需要占位的新提交被拒绝、Meter 保留原位点。恢复副本后确认 Meter 继续消费，重复事件只计一次。

<a id="35-自建-redis-sentinel零-pvc架构与故障降级边界"></a>

### Redis 故障时的业务行为

| 组件 / 场景 | 是否依赖 Redis | Redis 故障 / 切主期间行为 |
| --- | --- | --- |
| 在线网关（`uqp-gateway-serving`） | **否** | **零影响**（全内存快照 + 词法守卫） |
| 三个 Proxy 组（Spark / DB Proxy） | **否** | **零影响**（分页归属编码在 `queryId` 的 `bootId + groupSlug`，经 Headless DNS + `/livez` 路由） |
| 分析网关 · 已启用过租户临时额外并发的租户引擎 | 是 | 新提交无法确认占位时返回 `503 TENANT_QUOTA_UNAVAILABLE` |
| 分析网关 · 其他分析查询（关闭 `redisRequireReplicaAck` 时） | 是 | 占位异常时降级放行并计入 `uqp_slot_bypassed_total`；已提交查询正常翻页 |
| 分析网关 + Meter（生产配置 `redisRequireReplicaAck: true`） | 是（需 `+wait` 权限） | 网关放行需要占位的新查询前、Meter 提交已计量事件的 Kafka 位点前，写入均须获得至少一个副本确认。确认不足时新提交返回 `503`，Meter 保留位点重试 |

> [!WARNING]
> 开启 `redisRequireReplicaAck: true` 前，先给 Redis 账号授予 `+wait` 权限，排空按旧策略放行的查询，再滚动升级网关与 Meter 镜像。

<a id="按租户部署独占网关分析入口--在线入口"></a>

<a id="54-按租户部署独占网关分析入口--在线入口"></a>

## 租户独占网关

遵循 Console 零 K8s RBAC 边界，按 **Helm 部署 → 控制台登记交付 → 双向门禁生效** 闭环执行：

1. **在 `release.yaml` 追加 `dedicatedGateways` 条目**（Chart 自动渲染独立 Deployment、Service、PDB、NetworkPolicy 并注入 `uqp.owner-tenant=<tenant>`）：

```yaml
dedicatedGateways:
  - name: bi-analytic              # 生成 Deployment/Service: uqp-gateway-bi-analytic
    tenant: bi
    mode: analytic                 # analytic | serving
    replicas: 2
    tlsSecret: uqp-gateway-bi-tls  # 可选，省略则复用 uqp-gateway-tls
    trustedProxyCidrs: ["10.20.1.0/24"]
    clientNamespaceLabels:
      uqp.io/bi-client: "true"     # 可选，细化租户来源命名空间隔离
    resources:
      requests: { cpu: "2", memory: "4Gi" }
      limits:   { cpu: "4", memory: "4Gi" }
```

2. **按[同一份 values 验证、安装和升级](#同一份-values-验证安装和升级)发布**，为独占网关配置独立域名、入口路由与匹配 SAN 的证书，确认 Pod 通过 HTTPS `/uqp/readyz`。
3. **控制台确认交付与登记**：平台管理员在「审批与变更 → 标记已交付」（或「租户管理 → 资源与隔离 → 登记独占入口」）填入实际入口 `endpointUrl`、工作负载名 `gatewayName` 与交付单号，写入 `uqp_tenant_gateway`。
4. **验收双向门禁**（约 10s 分析刷新 / 30s 在线快照刷新后生效）：
   - 非归属租户访问独占网关 → `403 TENANT_GATEWAY_MISMATCH`；
   - 归属租户继续访问共享网关 → `403 USE_DEDICATED_GATEWAY`（响应体含 `dedicatedUrl` 提示切流）；
   - 归属租户访问独占网关 → 正常执行并继续受原有配额、允许清单与表权限约束。
5. **下线解绑顺序**：通知业务方切回共享入口 → 控制台「解除绑定」删除 `uqp_tenant_gateway` → 等待共享网关刷新放行 → 从 `dedicatedGateways` 移除条目并 `helm upgrade`。

## Adapter 迁移

Chart 0.2.0 起把分析入口 DB Proxy、在线入口 DB Proxy 和 Spark Proxy 三组工作负载（`uqp-db-adapter-analytic`、`uqp-db-adapter-serving`、`uqp-spark-adapter`）由 StatefulSet 改为 Deployment。每条新查询在签发 `queryId` 时嵌入当前进程的 128 位 `bootId` 与 `groupSlug`，不依赖 Redis。查询进行中若客户端或 Gateway 切换实例，Gateway 直接通过该组的 Headless DNS 与 `/livez` 定位 `bootId` 对应的 Pod IP，取页、重试末页、取消都回到原执行进程；原 Pod 退出后返回 `410 ADAPTER_OWNER_GONE`。三个 Adapter Deployment 均采用 `maxSurge: 1, maxUnavailable: 0`（滚动排空期间短暂存在 `N+1` 副本连接余量），并配合 10 秒排空前 `/readyz` 宽限期（`UQP_PRE_DRAIN_GRACE_SEC=10`）与 Gateway 侧 8 秒新 `bootId` DNS 传播宽限期，避免滚动发布期间的提交抖动与误判 `410`。新旧 Adapter 镜像、Gateway 镜像和 Chart 版本应作为同一发布组合核验。

首次安装直接使用上面的 Helm 命令。从 0.1.0 迁移时为 Adapter 查询安排维护窗口。仅依靠 kube rollout 不能保留 JDBC 游标。

1. 记录 `helm history` 的旧 revision、旧镜像及完整 values。把支持 Deployment `bootId` 路由的新 Gateway 和 Adapter 镜像 digest 填入发布文件（无需修改 `uqp-redis-secret`）。暂缓 GitOps 自动同步。关闭三组的新提交，保留旧分页和取消入口，逐 Pod 核对 `activeQueries` 和 `cachedResultBytes` 已归零。
2. 缩容原三个 StatefulSet 并等待旧 Pod 全部退出。Headless Service、外部 Secret、PG 组记录继续供原命名空间使用。
3. 用全套 values 升级 Helm release，等待 Gateway 和所有 Adapter 就绪。对三个 Proxy 组分别提交多页查询，从第二个 Gateway 拉下一页并取消。确认旧 Pod 退出、查询归属和错误行为后恢复新提交。

```bash
# 已暂停新提交并确认在途查询全部排空
adapters=(uqp-db-adapter-analytic uqp-db-adapter-serving uqp-spark-adapter)
for app in "${adapters[@]}"; do
  kubectl --context "$CTX" -n "$NS" scale "statefulset/$app" --replicas=0
  kubectl --context "$CTX" -n "$NS" wait --for=delete pod -l "app=$app" --timeout=40m
done
```

旧 Pod 全部退出后，执行[同一份 values 验证、安装和升级](#同一份-values-验证安装和升级)中的发布命令。

Helm 连集群发布时需要在此命名空间读取 StatefulSet；发现旧控制器时还需列举 Pod，确认其已退出。离线 `helm template` 和 GitOps 渲染阶段看不到现场状态，由发布流程执行同样的排空检查。

跨此版本回退时同样先停新提交并排空，再把三个新版 Deployment 缩到 0，确认 Pod 退出，随后以 `helm rollback` 恢复 0.1.0 的 revision。部署工具和现场入口各只保留一个发布者，避免回退时新旧控制器同时接流量。GitOps 和手工清单发布按相同顺序操作。

在隔离环境验证原 Proxy 存活时的跨网关翻页、末页重试与取消，以及原进程退出后返回 `410 ADAPTER_OWNER_GONE`。[查询归属验证脚本](tests/real_adapter_owner.py)

<a id="6-首次上线与放量"></a>
<a id="发布与首次初始化"></a>

## 首次接入的元数据

Console 完成 Flyway 迁移后，由数据库发布流程在该环境的配置库执行 `bootstrap-topology.sql`。以下命令从源码的本手册目录或离线交付包根目录执行。脚本登记一个 Spark Engine 及三个 Proxy 组。先在发布环境导出下列变量，六个组名称和 slug 直接使用 `uqp-production-settings` 的同名值。`UQP_NAMESPACE` 取发布清单的命名空间，`UQP_CLUSTER_DOMAIN` 取集群 DNS 域（通常为 `cluster.local`），`UQP_SPARK_POOL_NAME` 取真实 Spark Engine 名称，`UQP_SPARK_POOL_INITIAL_CONCURRENCY` 是该 Spark Engine 初始总并发上限，0 表示不限。

在能访问配置库的发布机上，使用 Bash 和 PostgreSQL 的 psql 客户端。设置 `PGSERVICE` 指向本站的 libpq 服务配置，选择与 Console 相同的数据库及 schema，并通过服务配置和受限的密码文件提供 TLS 与认证。数据库发布角色需能读取、插入、锁定下面两张表，并能创建临时表。

```shell
: "${PGSERVICE:?}"
psql -X --no-password \
  -v "namespace=${UQP_NAMESPACE:?}" -v "cluster_domain=${UQP_CLUSTER_DOMAIN:?}" \
  -v "db_analytic_name=${DB_ANALYTIC_GROUP_NAME:?}" -v "db_analytic_slug=${DB_ANALYTIC_GROUP_SLUG:?}" \
  -v "db_serving_name=${DB_SERVING_GROUP_NAME:?}" -v "db_serving_slug=${DB_SERVING_GROUP_SLUG:?}" \
  -v "spark_name=${SPARK_GROUP_NAME:?}" -v "spark_slug=${SPARK_GROUP_SLUG:?}" \
  -v "spark_pool=${UQP_SPARK_POOL_NAME:?}" -v "initial_pool_concurrency=${UQP_SPARK_POOL_INITIAL_CONCURRENCY:?}" \
  -f bootstrap-topology.sql
```

| `uqp_adapter_group.kind / entry` | `stateful_set` 及 Headless Service 名称 | `spark_pool` |
| --- | --- | --- |
| `DB / analytic` | `uqp-db-adapter-analytic` | NULL |
| `DB / serving` | `uqp-db-adapter-serving` | NULL |
| `SPARK / analytic` | `uqp-spark-adapter` | `UQP_SPARK_POOL_NAME` |

新组使用 `<Service>.<namespace>.svc.<cluster-domain>`、业务端口 8080 和初始策略 `ROUND_ROBIN`。重复执行会补齐缺失记录，并保留在 Console 调整过的调度策略和 Spark Engine 并发上限。已有名称、slug、服务、分析入口 Spark Engine 归属或部署身份发生冲突时，事务整体回滚；核对配置库和发布参数后再运行。并发发布或管理写入会短暂互斥；锁等待超时可重试。

随后按顺序在 Console 完成初始化。详细界面操作见[控制台操作手册](../../../docs/console-user-manual.md)。

1. **系统运维 → 入口允许网段**：分别配置分析入口与在线入口 CIDR（无默认放通，空列表拒绝一切非 `trusted` 流量）；
2. **资源池管理**：登记 Trino Engine 与 Trino 路由组、配置并应用 Trino Engine 保护上限、核对 Spark Proxy / DB Proxy 单实例并发上限；
3. **数据源管理**：登记五类引擎数据源、`permissionName`、分析/在线入口绑定与直连库加密凭据（在线只读账号须经 DBA 限只读）；在线入口 Trino 数据源须指向同一稳定协调器 URL（`require-single-coordinator=true`）；
4. **租户管理 & 账号管理**：建业务租户、允许清单、默认/自定义资源组、分组规则、部门/工号归属及服务账号。

生产在线网关（`uqp-gateway-serving`）启用 `uqp.serving.trino-protocol.require-single-coordinator=true`。标准 Trino 协议跨副本取页要求在线入口 Trino 数据源共用一个协调器 URL，可使用多个指向该 URL 的 Trino Engine 名称。该地址也须稳定指向持有这些查询的协调器。多个地址会使新的标准协议 Trino 查询返回 `MULTIPLE_SERVING_TRINO_COORDINATORS`。更换协调器地址前先停止接收这类新查询，待旧查询取完结果或取消，再切换配置。

<a id="4-企业身份权限中心与工号集成"></a>

## 企业身份、权限中心与工号集成

<a id="41-统一账号-id工号贯通约定"></a>

### 统一账号 ID（工号）贯通约定

UQP 全链路（企业 SSO `sub` → HR 员工路径 → 权限中心数据角色 → 租户成员 `uqp_tenant_member` → 控制台管理员 → Trino/Adapter 转发 JWT `sub` → 审计与用量计量）均以**企业稳定主账号 ID（例如工号 `100861` / `E0042`）**原样贯通。网关与控制台不做英文用户名格式假设，权限中心与 SSO 返回的账号字符串原样透传匹配。

<a id="42-默认企业-http-接口契约"></a>

### 默认企业 HTTP 接口契约

| 外部系统 | UQP 请求 | 期望响应示例 | 缓存、超时与降级 |
| --- | --- | --- | --- |
| **企业 SSO** | `POST <UQP_SSO_INTROSPECT_URL>`（表单 `token=<urlencoded>`） | `{"active":true,"sub":"100861","aud":"uqp-gateway","exp":1893456000}` | 网关超时 3s（Console 5s）；首次校验成功写入 PG `uqp_token_map`，复用窗口 `LEAST(12h, tokenExp)`；无效/错 aud 回 `401`，不可达回 `503` |
| **HR 组织接口** | `GET <UQP_HR_URL>/employees/{account}` | `{"employeeId":"100861","deptPath":["D0","D12","D1203"]}` | 完整身份缓存 5m；瞬时失败可复用 1h 内末次成功快照；`404` 视为无部门（按 `PERSON` 映射或落入 `public`） |
| **权限中心 · 角色** | `GET <UQP_AUTHZ_URL>/accounts/{account}/data-roles` | `{"roles":["sales_reader","bi_analyst"]}` | 缓存 60s；角色字符串与表授权原样精确比对 |
| **权限中心 · 表授权** | `POST <UQP_AUTHZ_URL>/table-grants`（JSON `{"tables":[{"permissionName":"warehouse","schema":"sales","table":"orders"}]}`） | `{"grants":[{"permissionName":"warehouse","schema":"sales","table":"orders","read":["sales_reader"],"write":[]}]}` | 缓存 60s（上限 200,000）；按动作取角色交集，JOIN 所有表均须通过，否则 `TABLE_DENIED`；无缓存且服务不可达回 `503 AUTHZ_UNAVAILABLE` |

<a id="43-企业非标协议对接方式二选一"></a>

### 企业非标协议对接方式（二选一）

当企业内网接口要求额外签名头、OAuth Client Credentials、专用 mTLS 或字段名不同时：
1. **轻量适配代理（推荐，零改 UQP 源码）**：在企业侧起一层薄适配服务，对外实现上表 4 个标准 HTTP 契约，对内转换企业自有认证与字段。
2. **替换 Java SPI 实现（内网二次开发）**：
   - 网关认证 SPI：[TokenAuthenticator](../../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)（默认：[DefaultSsoTokenAuthenticator.java](../../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultSsoTokenAuthenticator.java)）
   - 网关 HR 与表权限 SPI：[AccessAuthorizer](../../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)（默认：[DefaultAccessAuthorizer.java](../../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultAccessAuthorizer.java)）
   - 控制台企业目录与 SSO 客户端：[EnterpriseDirectory.java](../../uqp-console/src/main/java/io/uqp/console/clients/EnterpriseDirectory.java)、[SsoClient.java](../../uqp-console/src/main/java/io/uqp/console/clients/SsoClient.java)

> [!IMPORTANT]
> 网关与 Console 各自调用 SSO / HR / 权限中心，企业侧联调验收时**两处必须分别验证**。

<a id="44-租户接入四步联调与自动化-api"></a>

### 租户接入四步联调与自动化 API

1. **登记计算目标与建租户**：平台管理员先登记 Trino Engine、Spark Engine、DB Proxy 与业务数据源（约定好每个 catalog 的 `permissionName`），再建租户并配允许清单与默认资源组；同步确认 `public` 租户默认策略符合未归属工号的最低权限原则。
2. **配置租户归属**：在 Console 登记部门（`DEPT`）或个人（`PERSON`）映射。匹配优先级：**显式 `PERSON` > HR `deptPath` 最深 `DEPT` > `public`**；服务账号固定归属创建时指定的租户，客户端头不可伪造归属。
3. **区分入口凭据**：分析入口使用个人 SSO Token 或 `ETL`/`AGENT` 服务账号 JWT；在线入口仅接受 `SERVING` 服务账号 JWT、受在线入口允许网段与逐 CID 白名单约束。
4. **四项必测正反例**：① 有权表查询成功；② 无权表返回 `TABLE_DENIED`；③ 未归属工号落入 `public`；④ 在线 `SERVING` 账号查未授权 CID 返回 `DATASOURCE_DENIED`。同步演练转岗、离职（按人吊销）与表权限回收生效时延。

企业已有租户目录系统时，可直接调用 Console 平台管理员 API 同步：
- 建租户：`POST /api/v1/tenants`
- 登记/迁移成员：`POST /api/v1/tenants/{id}/members`（`{"kind":"DEPT","value":"D12"}`，冲突返 `409`，已批准迁移改用 `PUT`）
- 服务账号与签发：`POST /api/v1/service-accounts`、`POST /api/v1/service-accounts/{account}/tokens`

<a id="租户满额时给指定账号临时加并发"></a>
<a id="给租户或指定账号临时增加并发"></a>

<a id="45-给租户或指定账号临时增加并发"></a>

### 临时并发额度

平台管理员通过 Console 或 `POST /api/v1/quota-overrides` 签发租户级「临时额外并发」：
- **账号留空（全租户共享）**：`{"tenant":"bi","engine":"trino","extraConcurrency":2,"ttlSeconds":3600,"reason":"月结报表"}`
- **填写账号（单账号专属）**：在同请求体追加 `"account":"100861"`。

**运行语义**：分析网关优先分配共享名额，共享满额时再检查账号专属名额；到期后仅立即收紧**新提交**上限，在途查询不受中断。首次启用前须确保已执行 V4+ 迁移且 Redis 账号具备 `TIME` 与 `uqp:conc:tenant_extra_z:*` / `uqp:conc:tenant_extra_acct_z:*` 写删权限；首次启用后该租户引擎将持续要求 Redis 确认占位（不可降级放行）。

<a id="5-租户-spark-connect-池"></a>
<a id="6-租户专属-spark-enginespark-connect-430部署"></a>
<a id="external-spark"></a>

<a id="6-接入已有-spark-connect-池"></a>

## 接入已有 Spark Connect 池

Spark 服务方提供可从 UQP 网络访问的 Connect 端点、该池接受的令牌和一张获准读取的测试表。若使用 Iceberg，由服务方确认现有 catalog 可以读取该表。现场核对 Connect 服务版本与发布客户端的兼容性。[五引擎验收](#五种引擎的端到端验收)

1. **配置 Spark Proxy 连接。** 在 UQP 的 `uqp-production-settings` 中填写 `UQP_SPARK_CONNECT_URL`，例如 `sc://<host>:<port>`；端点使用 TLS 时采用 `sc://<host>:<port>/;use_ssl=true`，私有 CA 按[发布手册的配置输入](#配置输入)提供。把服务方发放的令牌放入 UQP Secret `uqp-scs-token` 的 `token` 键。确认 Spark Proxy 可以解析端点域名并连接对方开放的端口。
2. **登记池与租户。** 通过[拓扑初始化](#首次接入的元数据)把首个 Spark Engine 与实际 Spark Proxy 组对应。在 Console 登记 Spark 数据源，将池加入目标租户允许清单，并配置资源组和并发额度。接入另一个池时，由服务方先交付新端点和令牌。UQP 侧为它配置独立的 Spark Proxy 组与唯一 `groupSlug`，再登记该组和池的对应关系。
3. **从分析入口验收。** 用获授权的测试账号查询服务方提供的表，核对实际返回值、后端 `queryId` 和对应的完成事件。专属池还应验证其他租户会被拒绝。需要按查询归档 executor CPU 时，由 Spark 服务方在已有 Driver 接入版本匹配的 listener，UQP 归档作业消费对应 Kafka 主题。[Spark stage CPU 接入和验收](../usage-archive/README.md#spark-connect-在线-stage-cpu)

## 业务验收

### 已部署环境的只读检查

在部署及配置完成后，从获准访问入口的终端使用正式发布的 CLI。通过环境管理工具注入授权的 `BD_CLI_TOKEN` 和生产 CA 文件路径 `BD_CLI_CA_FILE`。将 `UQP_GATEWAY_HOST` 设为实际网关主机名及端口，`UQP_SMOKE_CATALOG` 设为该账号获准的数据源 catalog，在线入口使用 `c<cid>`。以下调用通过 HTTPS 提交只读 SQL，预期退出码为 0，标准输出仅一行 `1`。

```sh
: "${BD_CLI_TOKEN:?missing access token}" "${BD_CLI_CA_FILE:?missing CA file}"
java -jar artifacts/bd-cli.jar \
  --server "https://${UQP_GATEWAY_HOST:?missing gateway host}" \
  --catalog "${UQP_SMOKE_CATALOG:?missing authorized catalog}" \
  --read-only --client-tags release-smoke --output-format TSV --execute 'SELECT 1'
```

### 五种引擎的端到端验收

在能访问**分析网关**的客户端设置 `BD_CLI_SERVER`、`BD_CLI_TOKEN` 和信任网关证书的 `BD_CLI_CA_FILE`。将 `engine-probes.example.json` 复制成环境自己的 `engine-probes.json`，为每种引擎选一个已授权的目录、一条读取稳定小表的 SQL 和预期的一行 JSON。选用固定记录，避免使用不断变化的业务总量。Spark Engine 使用 Iceberg 时，请选 Hive Metastore 中登记的真实 Iceberg 表，以覆盖其对 S3 文件的读取。

```sh
python verify_engines.py engine-probes.json --cli /opt/uqp/bd-cli.jar
```

已安装 `bd-cli` 时可省略 `--cli`。脚本只需要 Python 标准库；凭据由 CLI 从运行环境读取。它向同一网关执行一次 `SHOW CATALOGS`，核对每个目录的 `Engine`，再用只读 Agent 模式查询五个真实后端。标准输出是一份 JSON 报告，包含各引擎的目录、查询 ID 和结果。任何目录缺失、类型错误、查询失败、超时、截断或结果不符都会返回非零退出码，其他可用引擎仍会接受检查。目录查询失败则整次验收失败。运行不需要 kubectl 或集群管理权限。

<a id="84-上线前放量验收-checklist"></a>

### 上线前放量验收

| # | 验收项 | 通过标准 |
| --- | --- | --- |
| 1 | 工作负载、探针与自建 Redis | 基础 8 个 Deployment 和本次 release 声明的独占网关与自建 Redis Sentinel（`uqp-redis` 3 Pod）全部 Ready；`check.py` 返回 `full_redundancy=true`；`/uqp/readyz`、Console `/readyz`、Adapter/Parser/Meter `/readyz` 均返回 200 |
| 2 | 网络隔离 | 未打标签命名空间无法访问网关/Console；引擎方验证普通 Pod 无法直连 Trino 或 Spark Connect 端口 |
| 3 | 五引擎探针 | `verify_engines.py` 退出码 0；`SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列；Trino/Spark/MySQL/Doris/ClickHouse 均返回预期结果与后端 `queryId` |
| 4 | 企业工号与表权限 | 有权表放行、无权表 `TABLE_DENIED`、未归属工号入 `public`、按人吊销在刷新周期内生效 |
| 5 | 独立在线入口与只读拦截（若启用） | 独立 `SERVING` 账号查授权 CID 成功并可翻页；未授权 CID 返 `DATASOURCE_DENIED`；写语句返 `READ_ONLY_MODE` |
| 6 | 独占网关双向门禁（若启用） | 非本租户连独占入口返 `403 TENANT_GATEWAY_MISMATCH`，本租户连共享入口返 `403 USE_DEDICATED_GATEWAY` |
| 7 | 跨副本翻页与故障演练 | 多页结果跨网关副本连续翻页无丢行；模拟 Redis 切主验证在线入口与 Proxy 组零影响、分析入口按约定降级恢复 |
| 8 | 计量与审计闭环 | 以同一 `queryId` 对齐引擎终态、Kafka 事件、Redis 1d/7d 计数及 Iceberg 归档明细（若启用） |
| 9 | 监控与告警（启用对应集成时） | 在现场已有的 Prometheus 中核对本次发布启用的采集目标与告警规则，确认目标可抓取、规则已加载。 |
| 10 | 真实行宽压测 | 按业务真实行宽压测百万行慢拉取，记录网关延迟、Proxy RSS/GC 与并发上限基线，确认后再分批放量 |

## 副本与维护

八个工作负载均默认运行两个副本。可在发布文件的 `replicas` 对象里只写需要覆盖的工作负载名与正整数，例如 `{"uqp-gateway": 3, "uqp-spark-adapter": 1}`。完整名称见 `release.example.json`。每个应用按主机名优先分散 Pod，跨主机容错需要至少两个可调度节点和足够资源。两个及以上副本各自拥有 `maxUnavailable: 1` 的 PodDisruptionBudget，用于限制节点维护等自愿驱逐。单副本部署须为节点维护安排停机窗口。将副本数降到 1 时，GitOps 同步应一并清理旧预算。

DB Proxy（`uqp-db-adapter`）扩容会增加后端可能打开的 JDBC 连接数。DB Proxy 和 Spark Proxy 的单实例并发上限按实例生效，扩容前需核对后端容量。新请求可分配给健康实例，已提交的查询仍在原 Pod 上执行和取页，缩容前应排空对应实例。

计量器副本共用同一 `UQP_KAFKA_GROUP_ID`。Kafka 按分区分派工作，多出的副本可在故障后接手。增加计量吞吐前需核对主题分区数，共享的客户端配置中应省略 `group.instance.id`，以便每个副本获得独立成员身份。

五种引擎的输入、输出和计算量由独立归档 CronJob 写入 Iceberg。若要补回 Kafka 漏投，请为 Trino、所有 Adapter 和 S3 收据入口配置独立投递。三个 Adapter 工作负载均读取收据 URL、CA 和令牌；可选的 `UQP_JDBC_RESOURCE_TRACE_ENABLED` 只传入两类 DB Proxy（分析/在线 `uqp-db-adapter`），由现场决定是否启用 Doris/MySQL 审计关联。在线 Meter 可通过 `uqp-production-settings.UQP_KAFKA_TOPICS` 增加受限恢复主题。[用量归档和引擎指标补录手册](../usage-archive/README.md)

计量器的 `/readyz` 要求实例已加入消费组、组协调器已应答订阅主题的只读位点查询，且 Redis 已应答 `PING`。已入组的空闲副本也可以就绪。Kafka 使用本消费组和主题的查询权限，Redis 账号需要 `PING` 权限。消费线程在轮询间隙检查，两次检查至少间隔 10 秒，Kafka 查询超时 2 秒，Redis 连接和读超时各 2 秒。HTTP 探针直接读最近的结果；初次检查、任一检查失败或结果已超过 90 秒时返回 503。批处理和重试退避可能推迟下一次检查。`/livez` 继续报告消费循环是否存活。

计量器的 `uqp_usage_meter_lag_seconds` 表示本实例最近一次处理的事件年龄。初次启动或空轮询后显示 0，Kafka 不可达时也可能显示 0。监控应另采集业务消费组各分区的已提交位点与日志末位点。排查时使用有查看位点权限的运维账号：

```shell
kafka-consumer-groups.sh --bootstrap-server "$UQP_KAFKA_BOOTSTRAP_SERVERS" --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$UQP_KAFKA_GROUP_ID" --describe
```

<a id="7-容量基线监控告警与排障速查"></a>

## 容量、监控与排障

<a id="71-默认生产容器规格与-jvm-基线guaranteed-内存"></a>

### 默认容器规格与 JVM 参数

生产 Chart 的默认资源如下，现场可通过 `resources` 和 `jvmOptions` 覆盖。

| 工作负载 | 默认 CPU (req/lim) | 默认内存 (req=lim) | 默认 JVM / 运行参数 | 扩容关注点 |
| --- | --- | --- | --- | --- |
| `uqp-gateway` | `2` / `4` | `4Gi` | 堆 `55%`、Direct `384m`、Pause `100ms` | 热路径已内置 Trino AST/JWT/CIDR/RG 缓存，按提交速率与翻页吞吐核对扩容效果 |
| `uqp-gateway-serving` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、Pause `50ms` | 零 PG/Redis，低延迟水平扩容 |
| `uqp-console` | `500m` / `2` | `1Gi` | 堆 `55%`、Direct `128m` | 控制面低 QPS，2 副本保高可用 |
| `uqp-db-adapter-analytic` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、`UQP_MAX_CONCURRENCY=24` | 扩容会按实例增加后端 JDBC 连接池上限，扩容前须核对业务库 `max_connections` |
| `uqp-db-adapter-serving` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、Pause `50ms`、`UQP_MAX_CONCURRENCY=24` | 同上；结果缓存门槛默认最大堆 `1/8`，可配 `UQP_RESULT_CACHE_MAX_BYTES` |
| `uqp-spark-adapter` | `1` / `2` | `3Gi` | 堆 `45%`、Direct `256m`、Arrow 堆外 `384MiB`、`UQP_MAX_CONCURRENCY=16` | 大结果集关注堆外 Arrow 内存与 Pod RSS 余量 |
| `uqp-sql-parser` | `2` / `2` | `1Gi` | `WEB_CONCURRENCY=2`（每进程独立 CPU 预算） | 网关已缓存 10 万条解析结果，仅 cache miss 触发 |
| `uqp-usage-meter` | `500m` / `1` | `1Gi` | 堆 `55%`、Direct `128m` | 副本数不超过 Kafka 审计主题分区数 |

### Adapter 监控

两个 DB Proxy 组（分析/在线入口）和 Spark Proxy 组都在 Pod 的 `metrics` 端口提供 `http://<pod-ip>:8090/metrics`。配置 Prometheus 按 Pod 发现目标，读取 `prometheus.io/scrape`、`prometheus.io/path` 和 `prometheus.io/port` 注解。入站策略仅允许带 `uqp.io/monitoring-client=true` 标签的命名空间访问 8090。Headless Service 的 8080 供对应网关提交、取页和取消查询，Kubernetes 探针也通过 8080 检查 `/readyz`。

| 指标 | 按 Pod 观察的含义 |
| --- | --- |
| `uqp_adapter_cached_result_bytes`、`uqp_adapter_result_cache_max_bytes` | 已缓存的结果字节数及接纳新查询的门槛，含待取行和供客户端重试的最近一页。 |
| `uqp_adapter_running_queries` | 已进入执行驱动且尚未返回的查询数。 |
| `uqp_adapter_draining` | 1 表示实例正在排空，0 表示正常接收查询。 |
| `uqp_adapter_rejected_total` | 因容量不足返回 `ADAPTER_FULL`（HTTP 429）的累计次数。`reason="concurrency"` 表示未取得并发名额，`reason="result_cache"` 表示结果缓存达到门槛。 |
| `uqp_audit_dropped_total{source="adapter"}` | 本进程累计丢失的审计记录数，与 `/readyz` 的 `droppedAuditRecords` 对应。按增量告警，发现丢失时用查询引擎记录核对计量。 |

运行数和拒单数按实例统计。Spark Proxy（`uqp-spark-adapter`）连接本组配置的 Spark Engine，结果缓存达到门槛时也可能在查询数据源凭证之前拒单。按 Pod 排查可直接定位需要处理的实例。

<a id="72-内置-prometheus-告警规则速查"></a>

### Prometheus 告警

开启 `monitoring.podMonitor.enabled: true` 与 `monitoring.prometheusRule.enabled: true` 后，Chart 自动部署 4 个 `PodMonitor`（覆盖共享网关、全部独占网关、Console、3 个 Proxy 组与 Meter）和 15 条告警规则（定义见 [monitoring.yaml](chart/templates/monitoring.yaml)）：

| 告警名 | 级别 | 触发条件 | 首要处置动作 |
| --- | --- | --- | --- |
| `UqpPodScrapeDown` | critical | 任一核心 Pod 抓取失败 ≥2m | 检查 Pod 事件、OOMKill、探针及网络策略 |
| `UqpConsoleDatabaseDown` | critical | `uqp_console_db_ready == 0` ≥1m | 检查 PG 连通性、TLS 证书与连接池耗尽 |
| `UqpGatewayConfigReloadFailing` | critical | 5m 内网关配置重载失败 >0 | 网关仍沿用末次健康快照；立即查 PG 连通性与权限 |
| `UqpServingSnapshotStale` | warning | 在线网关快照年龄 >120s | 检查 Console `/internal/v1/serving/snapshot` 与 `uqp-internal-tokens/serving` |
| `UqpGatewaySlotBypassed` | warning | 查询网关出现 Redis 占位绕过 | 检查 Sentinel 查主、数据与发现账号、节点连通性和副本延迟。启用副本确认时核对 `+wait` 权限，启用 TLS 时核对证书 |
| `UqpGatewayAuditDropped` | warning | 网关审计事件丢弃递增 | 检查 Kafka broker 连通、ACL 与队列背压 |
| `UqpAdapterRejectionsIncreasing` | warning | Adapter 429 拒单递增 | 区分 `reason="concurrency"`（并发满）或 `reason="result_cache"`（大结果缓存满） |
| `UqpUsageMeterLagHigh` / `RedisRetries` | warning | 计量延迟 >30s 或因 Redis 重试 | 查 Kafka 消费组位点与 Redis 写入延迟 |
| `UqpDeliveryPendingApprovalsStale` | info | 已批准待交付申请积压 >1h | 运维核对 Helm 交付待办并在控制台确认交付 |

<a id="73-生产高频故障一键排查表"></a>

### 常见故障

| 客户端现象 / 错误码 | 根因定位方向 | 快速核验命令 / 接口 |
| --- | --- | --- |
| `403 SOURCE_NOT_ALLOWED` | 来源 IP 未入当前入口允许网段，或反向代理 CIDR 未填 `trustedProxyCidrs` | 看报错体中的 `clientIp`，对照 Console「入口允许网段」与 Helm `trustedProxyCidrs` |
| `403 TENANT_GATEWAY_MISMATCH` / `USE_DEDICATED_GATEWAY` | 租户连错共享/独占网关入口 | 按报错体 `dedicatedUrl` 切流，或核对 `uqp_tenant_gateway` |
| `403 TABLE_DENIED` / `503 AUTHZ_UNAVAILABLE` | 权限中心无对应 `permissionName` 授权或权限服务超时 | Console「账号管理 → 个人账号 / HR 归属」核对工号与数据角色，确认 `permissionName` |
| `429 TENANT_QUOTA_FULL` / `CONCURRENCY_GROUP` / `ADAPTER_FULL` | 租户并发、资源组按引擎并发或 Adapter 单实例/结果缓存满 | Console「用量审计」查实时并发；`curl http://<adapter-pod>:8080/readyz` 看 `activeQueries` 与 `cachedResultBytes` |
| `410 ADAPTER_OWNER_GONE` | 翻页中途原 DB/Spark Proxy Pod 重启或被强制驱逐 | 查对应 Proxy 组 Pod 重启日志；由业务确认 SQL 幂等性后决定是否重提 |
| `503 PARSER_UNAVAILABLE` | 非 Trino 查询的 `uqp-sql-parser` 不可达或超时 | `kubectl -n $NS logs deploy/uqp-sql-parser --tail=100` |
| Kafka 计量积压排查 | 消费组位点落后 | `kafka-consumer-groups.sh --bootstrap-server "$BROKERS" --command-config "$CFG" --group "$GROUP" --describe` |

<a id="8-密钥轮换扩缩容回滚与上线验收"></a>

## 密钥轮换、扩缩容与回滚

<a id="81-零停机密钥轮换顺序"></a>

### 零停机密钥轮换顺序

| 密钥对象 | 零停机双阶段轮换步骤 |
| --- | --- |
| **转发签名密钥**（`uqp-forward-sign-*`） | ① 将新公钥 `<kid2>.pem` 追加到 `uqp-forward-sign-public`（同时分发给外部 Trino），等待各 Proxy 组（60s 自动重载）和 Trino 加载 → ② 将新私钥 `<kid2>.key` 写入 `uqp-forward-sign-private` 并改 `UQP_FORWARD_SIGN_KID=<kid2>` 滚动重启两类网关 → ③ 间隔 ≥10 分钟（> 5m JWT 有效期）后删除旧公钥 `<kid1>.pem`。 |
| **Console JWT 密钥**（`uqp-console-sign-*`） | ① 新公钥加入 `uqp-console-sign-public`（网关 30s 自动重载）→ ② 切 `UQP_CONSOLE_SIGN_KID` 滚动 Console → ③ 所有由旧密钥签发的服务账号 Token 全部换发或到期后再移除旧公钥。 |
| **Console AES 主密钥**（`uqp-console-master-key`） | ① 追加新版本 `v2.key` 并保留 `v1.key`，保持 `active-version=1` 验证可读 → ② 切换 `active-version=2` 滚动 Console（老密文仍用 `v1.key` 解密，新写入用 `v2.key`）→ ③ 重加密全部数据源凭据并备份 `v2.key` 后再归档 `v1.key`。 |
| **业务库凭据 / Spark Token** | 业务库凭据在 Console 直接更新，DB Proxy 60s 内热刷新池连接；Spark Token 轮换由池服务方和 UQP 运维约定切换时间，先排空该组查询，再同步替换服务端令牌与 Spark Proxy 的 Secret 并验证新查询。 |

<a id="82-proxy-组零丢页升级与缩容"></a>

### Proxy 组零丢页升级与缩容

三个 Proxy 组均为 Deployment（`maxSurge: 1, maxUnavailable: 0`），内置 10 秒排空前 `/readyz` 宽限期与 SIGTERM 自动排空（DB Proxy 默认 120s，Spark Proxy 默认 1800s），配合网关 8 秒新 `bootId` DNS 宽限期，常规滚动升级无须停机。**缩容或强制下线某组前**，先摘除新提交流量，逐 Pod 核对 `/readyz` 中 `activeQueries == 0` 且 `cachedResultBytes == 0` 后再缩容。

<a id="83-备份恢复与回滚闸门"></a>

### 备份恢复与回滚闸门

- **必备份三件套**：① UQP 配置库 PG（含 `flyway_schema_history`、`uqp_schema_history`）；② `uqp-console-master-key` 全历史版本（缺任一在用版本将无法解密历史业务库密码）；③ 当前生效的 `release.yaml` 与镜像 `@sha256` 清单。
- **回滚前闸门**：确认目标回退版本二进制兼容当前 PG schema（尤其跨 Flyway 迁移版本）及 Redis 配额协议；已启用的租户临时额外并发先撤销并等在途专属查询结束后再回退旧版程序。

## 从源码构建

在干净的工作目录构建，构建脚本会使用该目录的 `target/image-context` 和本地镜像标签文件。构建环境需要 Bash 和 Docker。以下命令从项目根目录生成供分析/在线网关、三个 Proxy 组（Adapter）、Console、解析器和计量器使用的五个镜像。

```bash
release_tag='uqp-rc-20261203'
./uqp-platform/deploy/k8s-local/scripts/build.sh --only gateway,adapter,console,meter,parser --tag "$release_tag"
```

独立发布 bd-cli 时，可用 JDK 25 和 Maven 在干净源码目录构建。下面的命令生成 `uqp-platform/bd-cli/target/bd-cli-1.0.0-SNAPSHOT.jar`，客户端通过 `BD_CLI_CA_FILE` 选用本环境 CA。

```bash
mvn -B -f uqp-platform/pom.xml -pl bd-cli -am clean package
```

发布平台将镜像推至目标 registry 后，在发布参数中填入该仓库返回的镜像摘要。本地 Docker image ID 用于识别本机验收版本。

<a id="2-离线打包与内网迁移"></a>

## 构建并移交发行包

从源码制作发行包需要 Python 3.12+、Git、Bash 和支持 `linux/amd64` 平台选择的 Docker Engine。首次从空缓存构建时需要能够下载项目锁定的基础镜像、Maven 和 Python 依赖。发布测试使用隔离的夹具。生产 PostgreSQL、Redis 和 Kafka 凭据只在部署和验收时提供；尤其不要将使用 `flushDB()` 的配额测试连接到业务 Redis。

以下步骤供发布团队使用。离线交付目录以一个已经核验的 `artifacts/` 存放 UQP 镜像包、CLI 和原始发布清单。两份 Chart、Redis 服务端 values、巡检、拓扑 SQL、验收工具及 Redis 镜像包放在它的上一级。构建机使用 Bash、Git、Helm、Python 3.12+、Docker 以及 GNU `sha256sum`。选择未使用的本地镜像标签，在仓库根目录指定发布提交 `REV`、标签 `RELEASE_TAG` 与尚不存在的绝对目录 `DELIVERY`。

重建历史发行包时，将 `REV` 指向原提交或标签。以下命令从该提交取出发布工具和源码，保留该版本的网关目录布局，并执行该版本的构建脚本。

```bash
set -euo pipefail
: "${REV:?发布提交或标签}" "${RELEASE_TAG:?镜像标签}" "${DELIVERY:?新的交付目录绝对路径}"
[[ "$DELIVERY" = /* ]]
mkdir "$DELIVERY"
commit=$(git rev-parse --verify "$REV^{commit}")
sources=$(mktemp -d)
trap 'rm -rf -- "$sources"' EXIT
git archive "$commit:uqp-platform/deploy" | tar -xf - -C "$sources"
prod="$sources/k8s-production"
redis="$sources/examples/redis-sentinel"
python3 "$prod/release.py" build --repo "$PWD" --rev "$commit" --tag "$RELEASE_TAG" \
  --output "$DELIVERY/artifacts" --save-images
python3 "$prod/release.py" verify "$DELIVERY/artifacts"
```

在同一个 Bash 会话继续。Redis 使用服务端 values 锁定的镜像，单独留存 linux/amd64 副本。五个 UQP 服务的 `images.tar` 由上一步生成。启用归档或其他可选组件时，现场还需预先镜像相应工作负载。

```bash
git archive --format=tar.gz --prefix=source/ --output="$DELIVERY/source.tar.gz" "$commit"
helm package "$prod/chart" -d "$DELIVERY"
helm package "$redis" -d "$DELIVERY"
cp "$redis/values-production.yaml" "$redis/check.py" "$prod/bootstrap-topology.sql" \
   "$prod/release.py" "$prod/verify_engines.py" "$prod/engine-probes.example.json" "$DELIVERY/"
redis_source=$(awk '$1 == "image:" {print $2}' "$redis/values-production.yaml")
[[ "$redis_source" == *@sha256:* ]]
docker pull --platform linux/amd64 "$redis_source"
docker tag "$redis_source" "uqp-redis-transfer:$RELEASE_TAG"
docker image save --platform linux/amd64 -o "$DELIVERY/redis-image.tar" "uqp-redis-transfer:$RELEASE_TAG"
(
  cd "$DELIVERY"
  sha256sum artifacts/SHA256SUMS source.tar.gz ./*.tgz values-production.yaml check.py bootstrap-topology.sql \
    release.py verify_engines.py engine-probes.example.json redis-image.tar > DELIVERY-SHA256SUMS
  sha256sum DELIVERY-SHA256SUMS
)
```

随包的 `source.tar.gz` 保存本次发布提交的源码和全部运行手册。通过独立可信渠道发送最后一行的 SHA-256 摘要。内网接收方在交付包根目录执行下列命令，现场通过环境变量提供可信摘要、镜像标签和目标仓库。先核验外层部署物与内层清单，再用交付的 `release.py` 验证原始 UQP 发行包。用现场有权限的账户登录内网镜像仓库后导入并推送。

```bash
set -euo pipefail
: "${DELIVERY_SHA256:?交付摘要}" "${RELEASE_TAG:?镜像标签}" "${REGISTRY:?内网仓库含项目路径}"
printf '%s  DELIVERY-SHA256SUMS\n' "$DELIVERY_SHA256" | sha256sum -c -
sha256sum -c DELIVERY-SHA256SUMS
python3 ./release.py verify ./artifacts
tar -xzf source.tar.gz
docker image load -i ./artifacts/images.tar
docker image load -i ./redis-image.tar
for image in uqp-gateway uqp-console uqp-adapter uqp-sql-parser uqp-usage-meter; do
  docker tag "$image:$RELEASE_TAG" "$REGISTRY/$image:$RELEASE_TAG"
  docker push "$REGISTRY/$image:$RELEASE_TAG"
done
docker tag "uqp-redis-transfer:$RELEASE_TAG" "$REGISTRY/redis:$RELEASE_TAG"
docker push "$REGISTRY/redis:$RELEASE_TAG"
```

把各次推送返回的仓库 digest 填入对应配置。五个 UQP 镜像填入现场 `release.yaml`。将 `values-production.yaml` 复制到交付目录外的现场文件，在其中把 `image` 改成内网 Redis 的 `仓库/redis@sha256:…`，令 `SERVER_VALUES` 指向此文件的绝对路径。确认集群节点能以现场凭据拉取这些镜像。保留已核验的交付原件。离线阅读本手册使用 `source/uqp-platform/deploy/k8s-production/README.md`，Redis 专册在 `source/docs/redis-sentinel-production.md`。保持 Shell 工作目录为交付包根目录，依次执行 [Redis 建主](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)、[UQP 发布](#同一份-values-验证安装和升级)和[拓扑初始化](#首次接入的元数据)。五引擎探针使用同目录的 `verify_engines.py`、现场 `engine-probes.json` 和 `--cli ./artifacts/bd-cli.jar`。

## 离线渲染

首次安装可使用示例中的独立命名空间 `uqp-prod`。从本地演示集群迁移时，先在新的命名空间部署生产应用，验证外部依赖与业务查询后，再切换入口流量。直接对同名开发工作负载做 server-side apply 会合并其已有配置，可能使同一环境变量同时含有 `value` 和 `valueFrom`，Kubernetes 会拒绝更新。已有生产部署正常沿用原命名空间。

在本目录使用 Python 3.10+ 和 PyYAML 6。将 `release.example.json` 复制为环境自己的 `release.json`，填写目标命名空间和五个发布镜像的完整 registry 路径及真实 SHA-256 摘要。注册表域名使用 FQDN 或显式端口。私有注册表拉取凭据需配置到命名空间的默认 ServiceAccount。网关经过可信反向代理时，可在发布文件中增加 `trustedProxyCidrs`，分别填写 `analytic`、`serving` 的代理 CIDR 数组；直连时省略。

```shell
python -B render.py release.json --output manifests.yaml
python -B -m unittest discover -s . -p test_render.py -v
```

命令仅访问本地文件。示例中的 `<digest>`、缺少的镜像、浮动标签和 `0.0.0.0/0` 代理信任范围均会使渲染失败。输出供 GitOps 或发布平台审核。容器默认采用生产级 CPU/内存配额（内存 requests 等于 limits）与固定百分比 `JAVA_TOOL_OPTIONS`，可通过 `resources` 和 `jvmOptions` 按工作负载覆盖。
