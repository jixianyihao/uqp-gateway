# UQP 生产部署与企业内网接入手册

> **适用对象**：发布运维（SRE / K8s）、公共数据库与消息队列（PG / Kafka）、企业身份与权限团队、数据平台团队（Redis 由本命名空间随仓库 Helm Chart 自建）。  
> **术语基准**：所有组件与治理概念以[概念与流程框架（术语唯一出处）](concepts.md)为准。  
> **架构边界**：`uqp-console` 严格保持**零 Kubernetes RBAC**（不连 K8s API），所有容器工作负载、副本、网络策略与租户独占网关均通过 Helm / GitOps 声明式交付。

**快速导航**：[0. 拓扑与交付阶段](#0-生产拓扑与上线阶段) · [1. 跨团队资源分工](#1-申请资源与分工) · [2. 离线打包与内网迁移](#2-离线打包与内网迁移) · [3. 基础设施、ConfigMap 与 Secret 全量清单](#3-基础设施与配置凭据清单) · [4. 企业身份、权限中心与工号集成](#4-企业身份权限中心与工号集成) · [5. Helm 生产部署与独占网关](#5-helm-生产部署与独占网关) · [6. 租户专属 Spark Engine 部署](#6-租户专属-spark-enginespark-connect-430部署) · [7. 容量基线、监控告警与排障](#7-容量基线监控告警与排障速查) · [8. 密钥轮换、回滚与上线验收](#8-密钥轮换扩缩容回滚与上线验收)

---

## 0. 生产拓扑与上线阶段

### 0.1 生产运行拓扑

```mermaid
flowchart LR
  subgraph ENTRY["接入层 (HTTPS 8443)"]
    CL1["统一查询客户端\nbd-cli / JDBC / BI / 调度 / Agent"] --> GW["查询网关\nuqp-gateway"]
    ADM["平台 / 租户管理员"] --> CON["控制面\nuqp-console"]
  end

  subgraph DATA["执行、解析与自建缓存层 (集群内网)"]
    GW --> TR["Trino Engine\n(原生转发验签 + 事件监听)"]
    GW --> SPA["Spark Proxy\nuqp-spark-adapter :8080"] --> SCS["Spark Engine\n(租户专属 Spark Connect 4.3.0)"]
    GW --> DBA["DB Proxy\nuqp-db-adapter-analytic :8080"] --> DB1[("直连业务库\nMySQL / Doris / CK")]
    GW --> PAR["SQL 解析器\nuqp-sql-parser :8090"]
    GW --> RD[("自建 Redis Sentinel\nuqp-redis 1主2从·无PVC\n并发占位 + 1d/7d 用量")]
  end

  subgraph INFRA["外部公共基础设施与企业系统"]
    CON --> PG[("PostgreSQL 15\nUQP 配置库")]
    CON --> TRDB[("Trino 原生资源组库")]
    PG -. "10s 热刷新" .-> GW
    CON -. "加密凭据" .-> DBA
    GW --> ENT["企业内网\nSSO / HR / 权限中心"]
    GW -. "审计" .-> KF[["Kafka"]]
    SPA -. "完成事件" .-> KF
    DBA -. "完成事件" .-> KF
    TR -. "完成事件" .-> KF
    KF --> MET["实时计量\nuqp-usage-meter :8081"] --> RD
    KF --> ARC["历史归档 (可选 CronJob)\nuqp-usage-archive"] --> S3[("Iceberg / HMS / S3")]
  end
```

### 0.2 上线八步流水线

```mermaid
flowchart LR
  S1["1. 申请外部资源\nK8s/PG/Kafka"] --> S2["2. 离线导入镜像\n锁定 @sha256"]
  S2 --> S3["3. 创建 ConfigMap\n与 Secret 凭据"]
  S3 --> S4["4. Helm 部署自建\nRedis Sentinel + UQP"]
  S4 --> S5["5. 初始化拓扑\nbootstrap-topology.sql"]
  S5 --> S6["6. 部署租户\nSpark Connect 池"]
  S6 --> S7["7. 控制台登记\n数据源/租户/网段"]
  S7 --> S8["8. 五引擎探针\n验收与灰度放量"]
```

### 0.3 基础工作负载与端口探针总表

核心统一查询平台包含 **6 个主工作负载**（默认各 2 副本；租户独占网关与 Spark Driver/Executor 另计）：

| 工作负载 | 镜像键 | 业务端口 | 指标端口 | 就绪探针 | 外部依赖 |
| --- | --- | --- | --- | --- | --- |
| `uqp-gateway` | `uqp-gateway` | HTTPS `8443` | HTTP `9404` (`/metrics`) | HTTPS `/uqp/readyz` | PG、Redis、Kafka、Parser、企业 SSO/HR/AuthZ |
| `uqp-console` | `uqp-console` | HTTPS `8443` | HTTPS `8443` (`/metrics`) | HTTPS `/readyz` | PG、Trino 原生资源组库、企业 SSO/HR/AuthZ |
| `uqp-db-adapter-analytic` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Console 凭据、Kafka、业务库 |
| `uqp-spark-adapter` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Spark Connect、Kafka |
| `uqp-sql-parser` | `uqp-sql-parser` | HTTP `8090` | — | HTTP `/readyz` | 无外部状态（纯 CPU 解析） |
| `uqp-usage-meter` | `uqp-usage-meter` | HTTP `8081` | HTTP `8081` (`/metrics`) | HTTP `/readyz` | Kafka（消费组）、Redis |

<details>
<summary><strong>高级扩展：可选独立在线只读入口工作负载（按需启用）</strong></summary>

仅当业务需要与主查询网关物理隔离、且零 PG / 零 Redis 依赖的独立在线只读链路时启用以下 2 个附加工作负载（不需要时可在 Helm `release.yaml` 中将其副本数调为 `0` 忽略）：

| 工作负载 | 镜像键 | 业务端口 | 指标端口 | 就绪探针 | 外部依赖 |
| --- | --- | --- | --- | --- | --- |
| `uqp-gateway-serving` | `uqp-gateway` | HTTPS `8443` | HTTP `9404` (`/metrics`) | HTTPS `/uqp/readyz` | **零 PG、零 Redis**；仅拉 Console 快照 + 发 Kafka |
| `uqp-db-adapter-serving` | `uqp-adapter` | HTTP `8080` (Headless) | HTTP `8090` (`/metrics`) | HTTP `/readyz` | **零 Redis**；Console 只读凭据、Kafka、只读业务库 |

</details>

---

## 1. 申请资源与分工

| 负责团队 | 上线前必须交付 | 使用组件 |
| --- | --- | --- |
| **K8s 平台** | 应用命名空间（含 3 台独立节点/可用区供自建无 PVC Redis Sentinel 调度，单节点预留 `32Gi` 内存）、租户计算命名空间、支持 NetworkPolicy 的 CNI、内部 DNS、私有镜像仓库与 `imagePullSecrets`、入口 Ingress/LB 及 TLS 证书、Prometheus 采集权限 | 全部工作负载、自建 `uqp-redis` 与 Spark 计算池 |
| **公共 PostgreSQL** | 独立 UQP 配置库（或专用 schema + owner 角色）、发布连接、备份恢复策略；另提供 Trino 原生资源组库连接（承载 Trino Engine 保护上限） | `uqp-gateway`、`uqp-console` |
| **UQP 自建 Redis Sentinel** | **无需申请外部公共 Redis**；由 UQP 团队使用本仓库 Chart [redis-sentinel](../uqp-platform/deploy/examples/redis-sentinel) 在同命名空间部署 1 主 2 从 + 3 Sentinel（零 PVC、TLS、ACL、`noeviction`、`WAIT 1` 副本确认），详见 [Redis Sentinel 生产部署与恢复](redis-sentinel-production.md) | 仅 `uqp-gateway`、`uqp-usage-meter` |
| **公共 Kafka** | Broker 列表、TLS/SASL 凭据、3 个审计主题（`uqp-audit-gateway` / `uqp-audit-trino` / `uqp-audit-adapter`）、可选 Spark CPU 主题、独立消费组与最小 ACL | 网关/Proxy/Trino 生产；Meter/Archive 消费 |
| **企业身份与权限** | SSO introspection 地址与 audience、HR 组织路径接口、账号数据角色与批量表授权接口、联调工号及正反例授权样本 | `uqp-gateway`、`uqp-console` |
| **数据与对象存储** | Trino 协调器（配置网关转发验签与完成事件 listener）、业务库只读/读写账号（MySQL/Doris/CK）、Hive Metastore URI、S3 endpoint/bucket/prefix 及租户 AK/SK | Trino 路由组、DB Proxy、Spark Engine、Archive |

---

## 2. 离线打包与内网迁移

适用于无法访问公网的企业内网环境。整个构建与移交流程不依赖公网拉包，所有部署清单强制使用不可变 `@sha256` 镜像摘要（渲染阶段会拒绝 `:latest` 或浮动标签）。

### 2.1 导出离线发行包（出网构建机）

```bash
# 1) 在干净 Git 提交上构建 5 个服务镜像、bd-cli.jar 与 SHA256SUMS
python3 uqp-platform/deploy/k8s-production/release.py build \
  --repo . --rev "<release-branch-or-tag>" --tag "<release-tag>" \
  --output /var/tmp/uqp-release/artifacts --save-images
python3 uqp-platform/deploy/k8s-production/release.py verify /var/tmp/uqp-release/artifacts

# 2) 打包离线 Helm Chart（生成 uqp-<version>.tgz 与自建 Redis Sentinel Chart）
helm package uqp-platform/deploy/k8s-production/chart -d /var/tmp/uqp-release/artifacts
helm package uqp-platform/deploy/examples/redis-sentinel -d /var/tmp/uqp-release/artifacts
```

移交清单包含：`images.tar`（5 个 UQP 运行镜像；内网同步导入自建 Redis 镜像）、`uqp-*.tgz`、`redis-sentinel-cache-*.tgz`、`bd-cli.jar`（无内置开发 CA）、`release-manifest.json`、`SHA256SUMS` 与 `bootstrap-topology.sql`。

### 2.2 导入企业内网仓库并锁定 Digest（内网发布机）

```bash
cd /path/to/artifacts
sha256sum -c SHA256SUMS
docker image load --input images.tar

# 推送到内网私有仓库并记录每个镜像返回的 @sha256:<digest>
REG="registry.corp.internal/uqp"
TAG="<release-tag>"
for img in uqp-gateway uqp-console uqp-adapter uqp-sql-parser uqp-usage-meter; do
  docker tag "${img}:${TAG}" "${REG}/${img}:${TAG}"
  docker push "${REG}/${img}:${TAG}" | grep 'digest:'
done
```

> [!IMPORTANT]
> 生产 `release.yaml` 必须填入内网 `docker push` 实际返回的 `registry.corp.internal/uqp/<name>@sha256:...` 摘要，不可填构建机本地 Image ID 或浮动标签。详细离线验证见 [Kubernetes 应用发布手册](../uqp-platform/deploy/k8s-production/README.md#构建并移交发行包)。

---

## 3. 基础设施与配置凭据清单

### 3.1 命名空间标签（NetworkPolicy 入站边界）

Chart 默认开启严格入站 NetworkPolicy，必须为合法调用来源命名空间打标签（仅授予受控命名空间）：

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

### 3.2 `uqp-production-settings` ConfigMap 全量字段

在目标命名空间预建 ConfigMap `uqp-production-settings`（变更后须滚动重启对应工作负载）：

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
| `DB_ANALYTIC_GROUP_NAME` / `_SLUG` | 是 | `db-analytic-g1` / `dbag1`（小写字母数字，全局唯一） | `uqp-db-adapter-analytic` |
| `DB_SERVING_GROUP_NAME` / `_SLUG` | 是 | `db-serving-g1` / `dbsg1` | `uqp-db-adapter-serving` |
| `SPARK_GROUP_NAME` / `_SLUG` | 是 | `spark-pool-a` / `spka` | `uqp-spark-adapter` |
| `UQP_SPARK_CONNECT_URL` | 是 | `sc://spark-pool-a.uqp-spark.svc.cluster.local:443/;use_ssl=true` | `uqp-spark-adapter` |
| `UQP_SPARK_CA_FILE` | 可选 | `/etc/uqp/ca/ca.crt`（私有 CA 时设置） | `uqp-spark-adapter` |

### 3.3 全部 K8s Secret 与信任包清单

| 对象名（同命名空间） | 类型 | 必填 Key / 文件 | 消费组件 | 生成与安全要求 |
| --- | --- | --- | --- | --- |
| `uqp-ca-bundle` | ConfigMap | `ca.crt` | 全部 JVM 组件 | 覆盖内部 HTTPS、PG/Spark/企业接口私有 CA 链 |
| `uqp-redis-ca` | ConfigMap | `ca.crt` | `uqp-gateway`、`uqp-usage-meter` | 自建 Redis Sentinel（`uqp-redis`）服务端 CA 证书 |
| `redis-sentinel-auth` | Secret | `redis-password`, `sentinel-password`, `quota-password`, `discovery-password` | 自建 `uqp-redis` | 4 个独立 ≥32 位十六进制密码；前两项仅供 Redis/Sentinel 内部管理 |
| `redis-sentinel-tls` | Secret | `ca.crt`, `tls.crt`, `tls.key` | 自建 `uqp-redis` | DNS SAN 覆盖 `uqp-redis-{0,1,2}.uqp-redis-headless.<ns>.svc.cluster.local` + IP SAN `127.0.0.1`，EKU 同时含 `serverAuth` 与 `clientAuth` |
| `uqp-postgres-secret` | Secret | `password` | `uqp-gateway`、`uqp-console` | UQP 配置库应用角色密码 |
| `uqp-redis-secret` | Secret | `uri`, `sentinel-user`, `sentinel-password` | `uqp-gateway`、`uqp-usage-meter` | `uri` 使用 `uqp-quota`（取 `quota-password`）；`sentinel-user=uqp-discovery`，`sentinel-password` 取 `redis-sentinel-auth` 的 `discovery-password`（详见 [Sentinel 手册](redis-sentinel-production.md)） |
| `uqp-console-trino-rg` | Secret | `url`, `user`, `password` | `uqp-console` | Trino 原生资源组库连接（承载 Trino Engine 保护上限） |
| `uqp-gateway-tls` | Secret | `server.pem`（证书链+私钥合并 PEM） | `uqp-gateway`、`uqp-gateway-serving` | SAN 含对外域名及 `uqp-gateway.<ns>.svc` / `uqp-gateway-serving.<ns>.svc` |
| `uqp-console-tls` | Secret | `tls.crt`, `tls.key` | `uqp-console` | SAN 含管理域名及 `uqp-console.<ns>.svc` |
| `uqp-forward-sign-private` | Secret | `<forward-kid>.key`（RSA-2048 私钥） | 仅两类网关 | 签发 5 分钟后端转发 JWT；严禁挂给 Proxy 或 Console |
| `uqp-forward-sign-public` | Secret | `<forward-kid>.pem`（可存多版） | 3 个 Proxy 组（及外部 Trino） | 网关转发验签公钥；轮换期保留新旧公钥 |
| `uqp-console-sign-private` | Secret | `<console-kid>.key`（RSA-2048 私钥） | 仅 `uqp-console` | 签发服务账号 JWT |
| `uqp-console-sign-public` | Secret | `<console-kid>.pem`（可存多版） | 两类网关 | 校验服务账号 JWT |
| `uqp-console-master-key` | Secret | `active-version`（如 `v1`）, `v1.key` | 仅 `uqp-console` | Base64 编码 32 字节 AES-256-GCM 主密钥，**必须异地加密备份** |
| `uqp-serving-hmac` | Secret | `key`（≥32 字节随机串） | 仅 `uqp-gateway-serving` | 在线入口 JSON 异步句柄签名密钥 |
| `uqp-scs-token` | Secret | `token` | `uqp-spark-adapter` | 与对应 Spark Connect Driver 的 `SPARK_CONNECT_AUTHENTICATE_TOKEN` 一致 |
| `uqp-internal-tokens` | Secret | `serving`, `adapter`（独占 DB Proxy 追加 `adapter-<poolName>`） | Console 校验；在线网关挂 `serving`；DB Proxy 挂 `adapter` 或专属 key | 至少 32 字节随机令牌；独占池令牌隔离见 [concepts.md §9](concepts.md#9-已生效-vs-仅声明诚实现状) |
| `uqp-kafka-gateway` / `-adapter` / `-meter` | Secret（3 个） | `client.properties` + truststore/keystore | 对应三类组件，挂载 `/etc/uqp/kafka` | 按角色隔离生产/消费 ACL，不共享高权 Kafka 账号 |

```bash
# 快速生成 RSA 签名密钥对与 32 字节 AES 主密钥示例（在安全堡垒机执行）
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out gw-k1.key
openssl rsa -in gw-k1.key -pubout -out gw-k1.pem
openssl rand -base64 32 > v1.key
```

### 3.4 公共 PostgreSQL 最小权限规范

- **UQP 配置库**：推荐独立库或专用 schema + owner 角色。分析网关使用 `flyway_schema_history`，Console 使用 `uqp_schema_history`，首次安装与升级由启动进程自动执行迁移（免授 `SUPERUSER` 或跨库权限）。发布机执行拓扑初始化的角色需 `TEMP` 及 `uqp_spark_pool`、`uqp_adapter_group` 的读/插/锁权限。
- **Trino 原生资源组库**（`uqp-console-trino-rg`）：授权目标 schema 元数据可见、`resource_groups` / `selectors` 表读写行锁、主键序列及 advisory lock。
- **上线前对应用账号和发布账号均执行核对**（确保落入同一库与 schema）：

```sql
SELECT current_database(), current_schema(), current_user;
```

### 3.5 自建 Redis Sentinel（零 PVC）架构与故障降级边界

生产默认采用**同命名空间自建零 PVC 1 主 2 从 + 3 Sentinel**（Chart：[uqp-platform/deploy/examples/redis-sentinel](../uqp-platform/deploy/examples/redis-sentinel)，完整安装、切主、迁移与冷恢复见 [Redis Sentinel 生产部署与恢复](redis-sentinel-production.md)），开启 TLS、具名 ACL（`uqp-quota` + `uqp-discovery`）、`noeviction`（`maxmemory=12gb` / 容器 `32Gi`）与 `WAIT 1` 副本确认（`redisRequireReplicaAck: true`）。如需复用已有托管主从高可用 Redis（固定可写域名），可省略 `redisSentinel` 段并直接通过 `uqp-redis-secret/uri` 接入。

| 组件 / 场景 | 是否依赖 Redis | Redis 故障 / 切主期间行为 |
| --- | --- | --- |
| 在线网关（`uqp-gateway-serving`） | **否** | **零影响**（全内存快照 + 词法守卫） |
| 三个 Proxy 组（Spark / DB Proxy） | **否** | **零影响**（分页归属编码在 `queryId` 的 `bootId + groupSlug`，经 Headless DNS + `/livez` 路由） |
| 分析网关 · 已启用过租户临时额外并发的租户引擎 | 是 | 无法确认占位时返回 `503 TENANT_QUOTA_UNAVAILABLE`（严控不超发） |
| 分析网关 · 其他分析查询（默认 `redisRequireReplicaAck: false`） | 是 | 占位异常时降级放行并计入 `uqp_slot_bypassed_total`；已提交查询正常翻页 |
| 分析网关 + Meter（开启 `redisRequireReplicaAck: true`） | 是（需 `+wait` 权限） | 占位写入和 Meter 提交 Kafka 位点前须获 ≥1 副本确认（默认等待 100ms），不足时新提交返回 `503`、Meter 保留位点重试 |

> [!WARNING]
> 开启 `redisRequireReplicaAck: true` 前，先给 Redis 账号授予 `+wait` 权限，排空按旧策略放行的查询，再滚动升级网关与 Meter 镜像。

### 3.6 公共 Kafka 主题与 ACL 矩阵

| 主题名 | 建议保留期 | 生产者（WRITE） | 消费者（READ + DESCRIBE） |
| --- | --- | --- | --- |
| `uqp-audit-gateway` | ≥ 7 天 | `uqp-gateway`、`uqp-gateway-serving` | `uqp-usage-archive`（可选） |
| `uqp-audit-trino` | ≥ 7 天 | Trino Engine 完成事件 listener | `uqp-usage-meter`、`uqp-usage-archive` |
| `uqp-audit-adapter` | ≥ 7 天 | 三个 Proxy 组 | `uqp-usage-meter`、`uqp-usage-archive` |
| `uqp-spark-stage-cpu`（可选） | ≥ 7 天 | 租户 Spark Driver listener | `uqp-usage-archive` |

---

## 4. 企业身份、权限中心与工号集成

### 4.1 统一账号 ID（工号）贯通约定

UQP 全链路（企业 SSO `sub` → HR 员工路径 → 权限中心数据角色 → 租户成员 `uqp_tenant_member` → 控制台管理员 → Trino/Adapter 转发 JWT `sub` → 审计与用量计量）均以**企业稳定主账号 ID（例如工号 `100861` / `E0042`）**原样贯通。网关与控制台不做英文用户名格式假设，权限中心与 SSO 返回的账号字符串原样透传匹配。

### 4.2 默认企业 HTTP 接口契约

| 外部系统 | UQP 请求 | 期望响应示例 | 缓存、超时与降级 |
| --- | --- | --- | --- |
| **企业 SSO** | `POST <UQP_SSO_INTROSPECT_URL>`（表单 `token=<urlencoded>`） | `{"active":true,"sub":"100861","aud":"uqp-gateway","exp":1893456000}` | 网关超时 3s（Console 5s）；首次校验成功写入 PG `uqp_token_map`，复用窗口 `LEAST(12h, tokenExp)`；无效/错 aud 回 `401`，不可达回 `503` |
| **HR 组织接口** | `GET <UQP_HR_URL>/employees/{account}` | `{"employeeId":"100861","deptPath":["D0","D12","D1203"]}` | 完整身份缓存 5m；瞬时失败可复用 1h 内末次成功快照；`404` 视为无部门（按 `PERSON` 映射或落入 `public`） |
| **权限中心 · 角色** | `GET <UQP_AUTHZ_URL>/accounts/{account}/data-roles` | `{"roles":["sales_reader","bi_analyst"]}` | 缓存 60s；角色字符串与表授权原样精确比对 |
| **权限中心 · 表授权** | `POST <UQP_AUTHZ_URL>/table-grants`（JSON `{"tables":[{"permissionName":"warehouse","schema":"sales","table":"orders"}]}`） | `{"grants":[{"permissionName":"warehouse","schema":"sales","table":"orders","read":["sales_reader"],"write":[]}]}` | 缓存 60s（上限 200,000）；按动作取角色交集，JOIN 所有表均须通过，否则 `TABLE_DENIED`；无缓存且服务不可达回 `503 AUTHZ_UNAVAILABLE` |

### 4.3 企业非标协议对接方式（二选一）

当企业内网接口要求额外签名头、OAuth Client Credentials、专用 mTLS 或字段名不同时：
1. **轻量适配代理（推荐，零改 UQP 源码）**：在企业侧起一层薄适配服务，对外实现上表 4 个标准 HTTP 契约，对内转换企业自有认证与字段。
2. **替换 Java SPI 实现（内网二次开发）**：
   - 网关认证 SPI：[TokenAuthenticator](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)（默认：[DefaultSsoTokenAuthenticator.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultSsoTokenAuthenticator.java)）
   - 网关 HR 与表权限 SPI：[AccessAuthorizer](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/UqpSpis.java)（默认：[DefaultAccessAuthorizer.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultAccessAuthorizer.java)）
   - 控制台企业目录与 SSO 客户端：[EnterpriseDirectory.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/clients/EnterpriseDirectory.java)、[SsoClient.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/clients/SsoClient.java)

> [!IMPORTANT]
> 网关与 Console 各自调用 SSO / HR / 权限中心，企业侧联调验收时**两处必须分别验证**。

### 4.4 租户接入四步联调与自动化 API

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

### 4.5 给租户或指定账号临时增加并发

平台管理员通过 Console 或 `POST /api/v1/quota-overrides` 签发租户级「临时额外并发」：
- **账号留空（全租户共享）**：`{"tenant":"bi","engine":"trino","extraConcurrency":2,"ttlSeconds":3600,"reason":"月结报表"}`
- **填写账号（单账号专属）**：在同请求体追加 `"account":"100861"`。

**运行语义**：分析网关优先分配共享名额，共享满额时再检查账号专属名额；到期后仅立即收紧**新提交**上限，在途查询不受中断。首次启用前须确保已执行 V4+ 迁移且 Redis 账号具备 `TIME` 与 `uqp:conc:tenant_extra_z:*` / `uqp:conc:tenant_extra_acct_z:*` 写删权限；首次启用后该租户引擎将持续要求 Redis 确认占位（不可降级放行）。

---

## 5. Helm 生产部署与独占网关

<a id="6-首次上线与放量"></a>

### 5.1 完整生产级 `release.yaml` 参考模板

```yaml
namespace: uqp-prod
imagePullSecrets:
  - name: corp-registry-cred

# 全部强制使用内网仓库返回的不可变 @sha256 摘要
images:
  uqp-gateway: registry.corp.internal/uqp/uqp-gateway@sha256:<digest>
  uqp-console: registry.corp.internal/uqp/uqp-console@sha256:<digest>
  uqp-adapter: registry.corp.internal/uqp/uqp-adapter@sha256:<digest>
  uqp-sql-parser: registry.corp.internal/uqp/uqp-sql-parser@sha256:<digest>
  uqp-usage-meter: registry.corp.internal/uqp/uqp-usage-meter@sha256:<digest>

# 副本数 ≥ 2 时自动生成 PDB (maxUnavailable: 1) 与按主机分散调度
replicas:
  uqp-gateway: 2
  uqp-gateway-serving: 2
  uqp-console: 2
  uqp-db-adapter-analytic: 2
  uqp-db-adapter-serving: 2
  uqp-spark-adapter: 2
  uqp-sql-parser: 2
  uqp-usage-meter: 2

# 经过反向代理/LB 时仅填确切代理网段（禁止 0.0.0.0/0）；直连留空
trustedProxyCidrs:
  analytic: ["10.20.1.0/24"]
  serving: ["10.20.2.0/24"]

# 默认对接同命名空间自建零 PVC Redis Sentinel（uqp-redis）并开启 WAIT 1 副本确认
# 若改用外部托管固定可写域名 Redis，移除 redisSentinel 段并按需调整 redisRequireReplicaAck
redisRequireReplicaAck: true
redisSentinel:
  masterName: mymaster
  nodes:
    - uqp-redis-0.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-1.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-2.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
  caConfigMap: uqp-redis-ca

# 可选：为在线网关持久化快照缓存，避免 Console 维护期间 Pod 重建冷启动失败
servingSnapshotCache:
  enabled: true
  storageClassName: corp-rwx-storage
  accessModes: ["ReadWriteMany"]
  size: 64Mi

# 按租户独占网关（无独占租户时置空 []）
dedicatedGateways: []

# 内置 Prometheus PodMonitor 与 15 条告警规则（需集群已装 Prometheus Operator CRD）
monitoring:
  podMonitor:
    enabled: true
    consoleTls:
      caConfigMap: uqp-ca-bundle
      caConfigMapKey: ca.crt
  prometheusRule:
    enabled: true
  interval: "30s"
  labels:
    release: kube-prometheus-stack

# 可选：Kafka -> Iceberg 历史用量归档 CronJob
archive:
  enabled: false
  image: ""
  schedule: "*/5 * * * *"
  stageCPU:
    enabled: false
```

### 5.2 标准安装、升级与回滚命令

首次安装期间先关闭对外入口流量：

```bash
cd uqp-platform/deploy/k8s-production
export CTX="<target-kube-context>"
export NS="uqp-prod"

# 0) 先部署自建零 PVC Redis Sentinel（1 主 2 从 + 3 Sentinel）并授权首次空主
helm lint ../examples/redis-sentinel --strict -f ../examples/redis-sentinel/values-production.yaml
helm install uqp-redis ../examples/redis-sentinel --kube-context "$CTX" -n "$NS" \
  -f ../examples/redis-sentinel/values-production.yaml
# 确认 3 个 Sentinel 均返回 PONG 且指向 uqp-redis-0 后执行一次建库许可（详见 redis-sentinel-production.md）
kubectl --context "$CTX" -n "$NS" exec uqp-redis-0 -c redis -- touch /run/cache/allow-bootstrap
kubectl --context "$CTX" -n "$NS" rollout status statefulset/uqp-redis --timeout=10m
python3 ../examples/redis-sentinel/check.py --context "$CTX" --namespace "$NS" --release uqp-redis

# 1) UQP 静态校验与服务端 dry-run
helm lint ./chart -n "$NS" -f release.yaml
helm template uqp ./chart -n "$NS" -f release.yaml | \
  kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -

# 2) 安装 / 升级（离线环境可将 ./chart 替换为 uqp-<version>.tgz）
helm upgrade --install uqp ./chart \
  --kube-context "$CTX" -n "$NS" -f release.yaml --wait --timeout 15m

# 3) 确认 8 个基础工作负载与 EndpointSlice 全部就绪
kubectl --context "$CTX" -n "$NS" get deployment,pod,pdb,endpointslice

# 4) 查看发布历史与按需回滚（先确认 PG 迁移向下兼容且已排空受影响 Adapter）
helm history uqp --kube-context "$CTX" -n "$NS"
# helm rollback uqp <REV> --kube-context "$CTX" -n "$NS" --wait --timeout 20m
```

### 5.3 首次拓扑初始化与控制台配置顺序

待 `uqp-console` 首次就绪并完成 Flyway（V1–V9）后，在具备配置库发布权限的机器上执行 `bootstrap-topology.sql`（幂等事务，登记 3 个默认 Proxy 组与首个 Spark Engine）：

```bash
export PGSERVICE="uqp-prod-release"
psql -X --no-password \
  -v "namespace=${NS}" -v "cluster_domain=cluster.local" \
  -v "db_analytic_name=db-analytic-g1" -v "db_analytic_slug=dbag1" \
  -v "db_serving_name=db-serving-g1"   -v "db_serving_slug=dbsg1" \
  -v "spark_name=spark-pool-a"         -v "spark_slug=spka" \
  -v "spark_pool=spark-pool-a"         -v "initial_pool_concurrency=20" \
  -f uqp-platform/deploy/k8s-production/bootstrap-topology.sql
```

随后按顺序在 Console 完成初始化（详细界面图文步骤见[控制台操作手册](console-user-manual.md)）：
1. **系统运维 → 入口允许网段**：分别配置分析入口与在线入口 CIDR（无默认放通，空列表拒绝一切非 `trusted` 流量）；
2. **资源池管理**：登记 Trino Engine 与 Trino 路由组、配置并应用 Trino Engine 保护上限、核对 Spark Proxy / DB Proxy 单实例并发上限；
3. **数据源管理**：登记五类引擎数据源、`permissionName`、分析/在线入口绑定与直连库加密凭据（在线只读账号须经 DBA 限只读）；在线入口 Trino 数据源须指向同一稳定协调器 URL（`require-single-coordinator=true`）；
4. **租户管理 & 账号管理**：建业务租户、允许清单、默认/自定义资源组、分组规则、部门/工号归属及服务账号。

<a id="按租户部署独占网关分析入口--在线入口"></a>

### 5.4 按租户部署独占网关（分析入口 / 在线入口）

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

2. **执行 `helm lint` + `helm upgrade --wait`**，为独占网关配置独立域名、入口路由与匹配 SAN 的证书，确认 Pod 通过 HTTPS `/uqp/readyz`。
3. **控制台确认交付与登记**：平台管理员在「审批与变更 → 标记已交付」（或「租户管理 → 资源与隔离 → 登记独占入口」）填入实际入口 `endpointUrl`、工作负载名 `gatewayName` 与交付单号，写入 `uqp_tenant_gateway`。
4. **验收双向门禁**（约 10s 分析刷新 / 30s 在线快照刷新后生效）：
   - 非归属租户访问独占网关 → `403 TENANT_GATEWAY_MISMATCH`；
   - 归属租户继续访问共享网关 → `403 USE_DEDICATED_GATEWAY`（响应体含 `dedicatedUrl` 提示切流）；
   - 归属租户访问独占网关 → 正常执行并继续受原有配额、允许清单与表权限约束。
5. **下线解绑顺序**：通知业务方切回共享入口 → 控制台「解除绑定」删除 `uqp_tenant_gateway` → 等待共享网关刷新放行 → 从 `dedicatedGateways` 移除条目并 `helm upgrade`。

---

<a id="5-租户-spark-connect-池"></a>

## 6. 租户专属 Spark Engine（Spark Connect 4.3.0）部署

生产 Spark Engine 采用 **Apache Spark 4.3.0（Scala 2.13）**。每个隔离租户部署「**1 个常驻 Connect Driver + 1 个专属 Spark Proxy（`uqp-spark-adapter`）+ 1 把独立 Connect Token**」，在独立租户计算命名空间运行。

### 6.1 隔离与网络配置要点

| 对象 | 生产配置约束 |
| --- | --- |
| **Driver Deployment** | 租户计算命名空间单副本，`strategy: Recreate`；绑定仅限本命名空间管理 Executor 的 ServiceAccount；Executor 使用预建低权限 `spark-executor` SA。 |
| **Driver 回连 Headless Service** | 开放 `7078`（Driver RPC）和 `7079`（BlockManager），必须设 `publishNotReadyAddresses: true` 使启动中的 Executor 可解析。 |
| **gRPC TLS 与 Token** | Driver 经 Secret 注入 `SPARK_CONNECT_AUTHENTICATE_TOKEN`，专属 Spark Proxy 挂载只读 `/etc/uqp/scs-token/token`。Connect 端口经独立 TLS Service（或同 Pod HTTP/2 TLS 边车监听 `127.0.0.1:15002`）暴露，Spark Proxy 配置 `sc://<池DNS>:443/;use_ssl=true` + `UQP_SPARK_CA_FILE`。 |
| **NetworkPolicy** | 443/15002 **仅放行对应专属 Spark Proxy**；按端口放行池内 7078/7079、shuffle、DNS、K8s API、HMS 和 S3，阻断其他租户与普通 Pod 访问。 |
| **S3 / HMS 身份** | 按租户分配 bucket/prefix 最小权限，Driver 与 Executor 注入同租户 AWS 凭据；与 Connect Token、企业用户 Token 彻底分离。 |

### 6.2 Driver 启动入口与配置模板

```bash
# Driver 容器前台入口（向下注入 POD_NAME / POD_NAMESPACE / DRIVER_DNS / SPARK_IMAGE）
exec /opt/spark/sbin/start-connect-server.sh --wait \
  --master k8s://https://kubernetes.default.svc:443 --deploy-mode client \
  --properties-file /etc/spark/pool/spark-defaults.conf \
  --conf "spark.kubernetes.namespace=${POD_NAMESPACE:?}" \
  --conf "spark.kubernetes.driver.pod.name=${POD_NAME:?}" \
  --conf "spark.driver.host=${DRIVER_DNS:?}" \
  --conf "spark.kubernetes.container.image=${SPARK_IMAGE:?}"
```

```properties
# /etc/spark/pool/spark-defaults.conf（基础池 + Iceberg/HMS/S3 + 可选 Stage CPU 采集）
spark.driver.bindAddress                                     0.0.0.0
spark.driver.port                                            7078
spark.blockManager.port                                      7079
spark.connect.grpc.binding.address                           127.0.0.1
spark.connect.grpc.binding.port                              15002
spark.connect.session.manager.defaultSessionTimeout          4h
spark.ui.enabled                                             false
spark.executor.instances                                     2
spark.kubernetes.authenticate.executor.serviceAccountName    spark-executor

# 直连 Iceberg（需确认现场 Iceberg 运行包匹配 Spark 4.3 并在同镜像验通小表读取后再启用）
spark.sql.defaultCatalog                                     ice
spark.sql.catalog.ice                                        org.apache.iceberg.spark.SparkCatalog
spark.sql.catalog.ice.type                                   hive
spark.sql.catalog.ice.uri                                    thrift://hms.corp.internal:9083
spark.sql.catalog.ice.warehouse                              s3://warehouse/tenant-a/
spark.sql.catalog.ice.io-impl                                org.apache.iceberg.aws.s3.S3FileIO
spark.sql.catalog.ice.s3.endpoint                            https://s3.corp.internal
spark.sql.catalog.ice.s3.path-style-access                   true
spark.sql.catalog.ice.client.region                          us-east-1
spark.kubernetes.executor.secretKeyRef.AWS_ACCESS_KEY_ID     pool-s3:access-key
spark.kubernetes.executor.secretKeyRef.AWS_SECRET_ACCESS_KEY pool-s3:secret-key

# 可选：按查询采集 Executor CPU（需在镜像放入 uqp-spark-stage-listener.jar + kafka-clients 3.9.2）
# spark.extraListeners                                       io.uqp.spark.StageCpuListener
# spark.uqp.stageCpu.sourceId                                prod-a
# spark.uqp.stageCpu.sparkPool                               spark-pool-a
# spark.uqp.stageCpu.bootstrapServers                        kafka.corp.internal:9093
# spark.uqp.stageCpu.topic                                   uqp-spark-stage-cpu
# spark.uqp.stageCpu.kafkaProperties                         /etc/spark/secrets/stage-cpu-producer.properties
```

### 6.3 新增第二个租户 Spark Engine 步骤

1. 为新池部署独立 Driver、Headless Service、TLS Service、独立 Token Secret 与 NetworkPolicy；
2. 部署独立 `uqp-spark-adapter` Deployment + Headless Service（独立组名与全局唯一小写字母数字 `groupSlug`，指定新池 `UQP_SPARK_CONNECT_URL` 与 Token）；
3. 在 Console「资源池管理 → Spark Engine」登记该 Spark Engine 及对应 Spark Proxy（可设 `ownerTenant` 独占归属），并在目标租户「允许清单」与「资源组」中绑定；
4. 验证：A 租户访问 B 租户 Spark Engine 被拒（`403 TENANT_POOL_FORBIDDEN` / `ADAPTER_POOL_FORBIDDEN`），A 租户查本池成功。

---

## 7. 容量基线、监控告警与排障速查

### 7.1 默认生产容器规格与 JVM 基线（Guaranteed 内存）

下表与 `chart` 内置默认值（`render.py`）保持一致，高并发场景通过 Helm `resources` 和 `jvmOptions` 覆盖：

| 工作负载 | 默认 CPU (req/lim) | 默认内存 (req=lim) | 默认 JVM / 运行参数 | 扩容关注点 |
| --- | --- | --- | --- | --- |
| `uqp-gateway` | `2` / `4` | `4Gi` | 堆 `55%`、Direct `384m`、Pause `100ms` | 热路径已内置 Trino AST/JWT/CIDR/RG 缓存，水平扩容即可线性提升提交与流式翻页吞吐 |
| `uqp-gateway-serving` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、Pause `50ms` | 零 PG/Redis，低延迟水平扩容 |
| `uqp-console` | `500m` / `2` | `1Gi` | 堆 `55%`、Direct `128m` | 控制面低 QPS，2 副本保高可用 |
| `uqp-db-adapter-analytic` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、`UQP_MAX_CONCURRENCY=24` | 扩容会按实例增加后端 JDBC 连接池上限，扩容前须核对业务库 `max_connections` |
| `uqp-db-adapter-serving` | `1` / `2` | `2Gi` | 堆 `55%`、Direct `256m`、Pause `50ms`、`UQP_MAX_CONCURRENCY=24` | 同上；结果缓存门槛默认最大堆 `1/8`，可配 `UQP_RESULT_CACHE_MAX_BYTES` |
| `uqp-spark-adapter` | `1` / `2` | `3Gi` | 堆 `45%`、Direct `256m`、Arrow 堆外 `384MiB`、`UQP_MAX_CONCURRENCY=16` | 大结果集关注堆外 Arrow 内存与 Pod RSS 余量 |
| `uqp-sql-parser` | `2` / `2` | `1Gi` | `WEB_CONCURRENCY=2`（每进程独立 CPU 预算） | 网关已缓存 10 万条解析结果，仅 cache miss 触发 |
| `uqp-usage-meter` | `500m` / `1` | `1Gi` | 堆 `55%`、Direct `128m` | 副本数不超过 Kafka 审计主题分区数 |

### 7.2 内置 Prometheus 告警规则速查

开启 `monitoring.podMonitor.enabled: true` 与 `monitoring.prometheusRule.enabled: true` 后，Chart 自动部署 4 个 `PodMonitor`（覆盖共享网关、全部独占网关、Console、3 个 Proxy 组与 Meter）和 15 条告警规则（定义见 [monitoring.yaml](../uqp-platform/deploy/k8s-production/chart/templates/monitoring.yaml)）：

| 告警名 | 级别 | 触发条件 | 首要处置动作 |
| --- | --- | --- | --- |
| `UqpPodScrapeDown` | critical | 任一核心 Pod 抓取失败 ≥2m | 检查 Pod 事件、OOMKill、探针及网络策略 |
| `UqpConsoleDatabaseDown` | critical | `uqp_console_db_ready == 0` ≥1m | 检查 PG 连通性、TLS 证书与连接池耗尽 |
| `UqpGatewayConfigReloadFailing` | critical | 5m 内网关配置重载失败 >0 | 网关仍沿用末次健康快照；立即查 PG 连通性与权限 |
| `UqpServingSnapshotStale` | warning | 在线网关快照年龄 >120s | 检查 Console `/internal/v1/serving/snapshot` 与 `uqp-internal-tokens/serving` |
| `UqpGatewaySlotBypassed` | warning | 查询网关出现 Redis 占位绕过 | 检查自建 Redis Sentinel（`uqp-redis`）主从状态、TLS 与 `+wait` 副本延迟 |
| `UqpGatewayAuditDropped` | warning | 网关审计事件丢弃递增 | 检查 Kafka broker 连通、ACL 与队列背压 |
| `UqpAdapterRejectionsIncreasing` | warning | Adapter 429 拒单递增 | 区分 `reason="concurrency"`（并发满）或 `reason="result_cache"`（大结果缓存满） |
| `UqpUsageMeterLagHigh` / `RedisRetries` | warning | 计量延迟 >30s 或因 Redis 重试 | 查 Kafka 消费组位点与 Redis 写入延迟 |
| `UqpDeliveryPendingApprovalsStale` | info | 已批准待交付申请积压 >1h | 运维核对 Helm 交付待办并在控制台确认交付 |

### 7.3 生产高频故障一键排查表

| 客户端现象 / 错误码 | 根因定位方向 | 快速核验命令 / 接口 |
| --- | --- | --- |
| `403 SOURCE_NOT_ALLOWED` | 来源 IP 未入当前入口允许网段，或反向代理 CIDR 未填 `trustedProxyCidrs` | 看报错体中的 `clientIp`，对照 Console「入口允许网段」与 Helm `trustedProxyCidrs` |
| `403 TENANT_GATEWAY_MISMATCH` / `USE_DEDICATED_GATEWAY` | 租户连错共享/独占网关入口 | 按报错体 `dedicatedUrl` 切流，或核对 `uqp_tenant_gateway` |
| `403 TABLE_DENIED` / `503 AUTHZ_UNAVAILABLE` | 权限中心无对应 `permissionName` 授权或权限服务超时 | Console「账号管理 → 个人账号 / HR 归属」核对工号与数据角色，确认 `permissionName` |
| `429 TENANT_QUOTA_FULL` / `CONCURRENCY_GROUP` / `ADAPTER_FULL` | 租户并发、资源组按引擎并发或 Adapter 单实例/结果缓存满 | Console「用量审计」查实时并发；`curl http://<adapter-pod>:8080/readyz` 看 `activeQueries` 与 `cachedResultBytes` |
| `410 ADAPTER_OWNER_GONE` | 翻页中途原 DB/Spark Proxy Pod 重启或被强制驱逐 | 查对应 Proxy 组 Pod 重启日志；由业务确认 SQL 幂等性后决定是否重提 |
| `503 PARSER_UNAVAILABLE` | 非 Trino 查询的 `uqp-sql-parser` 不可达或超时 | `kubectl -n $NS logs deploy/uqp-sql-parser --tail=100` |
| Kafka 计量积压排查 | 消费组位点落后 | `kafka-consumer-groups.sh --bootstrap-server "$BROKERS" --command-config "$CFG" --group "$GROUP" --describe` |

---

## 8. 密钥轮换、扩缩容、回滚与上线验收

### 8.1 零停机密钥轮换顺序

| 密钥对象 | 零停机双阶段轮换步骤 |
| --- | --- |
| **转发签名密钥**（`uqp-forward-sign-*`） | ① 将新公钥 `<kid2>.pem` 追加到 `uqp-forward-sign-public`（同时分发给外部 Trino），等待各 Proxy 组（60s 自动重载）和 Trino 加载 → ② 将新私钥 `<kid2>.key` 写入 `uqp-forward-sign-private` 并改 `UQP_FORWARD_SIGN_KID=<kid2>` 滚动重启两类网关 → ③ 间隔 ≥10 分钟（> 5m JWT 有效期）后删除旧公钥 `<kid1>.pem`。 |
| **Console JWT 密钥**（`uqp-console-sign-*`） | ① 新公钥加入 `uqp-console-sign-public`（网关 30s 自动重载）→ ② 切 `UQP_CONSOLE_SIGN_KID` 滚动 Console → ③ 所有由旧密钥签发的服务账号 Token 全部换发或到期后再移除旧公钥。 |
| **Console AES 主密钥**（`uqp-console-master-key`） | ① 追加新版本 `v2.key` 并保留 `v1.key`，保持 `active-version=v1` 验证可读 → ② 切换 `active-version=v2` 滚动 Console（老密文仍用 `v1.key` 解密，新写入用 `v2.key`）→ ③ 重加密全部数据源凭据并备份 `v2.key` 后再归档 `v1.key`。 |
| **业务库凭据 / Spark Token** | 业务库凭据在 Console 直接更新，DB Proxy 60s 内热刷新池连接；Spark Token 轮换需协调排空该池 Driver 与对应 Spark Proxy 后同步替换。 |

### 8.2 Proxy 组零丢页升级与缩容

三个 Proxy 组均为 Deployment（`maxSurge: 1, maxUnavailable: 0`），内置 10 秒排空前 `/readyz` 宽限期与 SIGTERM 自动排空（DB Proxy 默认 120s，Spark Proxy 默认 1800s），配合网关 8 秒新 `bootId` DNS 宽限期，常规滚动升级无须停机。**缩容或强制下线某组前**，先摘除新提交流量，逐 Pod 核对 `/readyz` 中 `activeQueries == 0` 且 `cachedResultBytes == 0` 后再缩容。

### 8.3 备份恢复与回滚闸门

- **必备份三件套**：① UQP 配置库 PG（含 `flyway_schema_history`、`uqp_schema_history`）；② `uqp-console-master-key` 全历史版本（缺任一在用版本将无法解密历史业务库密码）；③ 当前生效的 `release.yaml` 与镜像 `@sha256` 清单。
- **回滚前闸门**：确认目标回退版本二进制兼容当前 PG schema（尤其跨 Flyway 迁移版本）及 Redis 配额协议；已启用的租户临时额外并发先撤销并等在途专属查询结束后再回退旧版程序。

### 8.4 上线前放量验收 Checklist

```bash
# 1) 在获准访问分析入口的客户端执行五引擎端到端探针
# engine-probes.json 模板见 uqp-platform/deploy/k8s-production/engine-probes.example.json
export BD_CLI_SERVER="https://uqp-analytic.corp.internal"
export BD_CLI_TOKEN="<实名工号企业Token>"
export BD_CLI_CA_FILE="/etc/uqp/ca/ca.crt"
python3 uqp-platform/deploy/k8s-production/verify_engines.py engine-probes.json --cli /opt/uqp/bd-cli.jar > verification.json
```

| # | 验收项 | 通过标准 |
| --- | --- | --- |
| 1 | 工作负载、探针与自建 Redis | 核心 6 个 Deployment（及按需启用的扩展/独占网关）与自建 Redis Sentinel（`uqp-redis` 3 Pod）全部 Ready；`check.py` 返回 `full_redundancy=true`；`/uqp/readyz`、Console `/readyz`、Adapter/Parser/Meter `/readyz` 均返回 200 |
| 2 | 网络隔离 | 未打标签命名空间无法访问网关/Console；普通 Pod 无法直连 Trino 或 Spark Connect 端口 |
| 3 | 五引擎探针 | `verify_engines.py` 退出码 0；`SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列；Trino/Spark/MySQL/Doris/ClickHouse 均返回预期结果与后端 `queryId` |
| 4 | 企业工号与表权限 | 有权表放行、无权表 `TABLE_DENIED`、未归属工号入 `public`、按人吊销在刷新周期内生效 |
| 5 | 独立在线入口与只读拦截（若启用） | 独立 `SERVING` 账号查授权 CID 成功并可翻页；未授权 CID 返 `DATASOURCE_DENIED`；写语句返 `READ_ONLY_MODE` |
| 6 | 独占网关双向门禁（若启用） | 非本租户连独占入口返 `403 TENANT_GATEWAY_MISMATCH`，本租户连共享入口返 `403 USE_DEDICATED_GATEWAY` |
| 7 | 跨副本翻页与故障演练 | 多页结果跨网关副本连续翻页无丢行；模拟 Redis 切主验证在线入口与 Proxy 组零影响、分析入口按约定降级恢复 |
| 8 | 计量与审计闭环 | 以同一 `queryId` 对齐引擎终态、Kafka 事件、Redis 1d/7d 计数及 Iceberg 归档明细（若启用） |
| 9 | 监控与告警 | Prometheus 正常抓取全部 `PodMonitor` 目标，15 条 `PrometheusRule` 加载无报错 |
| 10 | 真实行宽压测 | 按业务真实行宽压测百万行慢拉取，记录网关延迟、Proxy RSS/GC 与并发上限基线，确认后再分批放量 |
