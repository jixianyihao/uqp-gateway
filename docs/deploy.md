# UQP 生产部署与运维手册

本手册覆盖 UQP **分析核心（Chart #1）**、**湖仓工作台（Chart #2）**、**自建 Redis Sentinel**、**可选历史用量归档（Iceberg）** 以及 **企业集成、密钥轮换与上线验收**。平台架构与权限规则见 [平台设计](design.md)，日常功能操作见 [使用指南](user-guide.md)。

---

## 1. 生产拓扑与两套 Helm Chart 隔离

两套 Chart 分别管理版本、数据库、Redis 与凭据边界；多部门共用一套平台，按租户、项目与配额隔离。旧版独立在线网关、DB/Spark Proxy 与 Python 解析器不在当前生产范围。

| 维度 | 分析核心 [uqp](../uqp-platform/deploy/k8s-production/chart) | 工作台 [uqp-workspace](../uqp-platform/deploy/k8s-workspace-production/chart) |
| --- | --- | --- |
| 工作负载（默认 2 副本） | `uqp-gateway`（HTTPS `8443` / 指标 `9404` / `/uqp/readyz`）<br>`uqp-console`（HTTPS `8443` 或内网 HTTP `8080` / `/readyz`）<br>`uqp-usage-meter`（HTTP `8081` / `/readyz`） | `uqp-workspace`（默认内网 HTTP `8080` 配合 Ingress 终结 TLS；开启 `tls.enabled=true` 时为 HTTPS `8443`；`/readyz`） |
| 命名空间示例 | `uqp-core` / `uqp-prod` | `uqp-workspace` |
| PostgreSQL 隔离 | **`uqp_gateway`**（账号 `uqp_app`/`uqp_admin`）+ **`trino_rg`**（`uqp_console_rg`） | **`uqp_workspace`**（独立账号 `uqp_workspace_app`，支持独立 PG 实例） |
| 缓存与凭据边界 | `uqp-redis-secret`、签名私钥与主密钥 | 独立 `uqp-workspace-redis-secret` 与工作台专用 Secret（Chart 拒绝核心 Secret 名称） |
| 外部依赖 | PG、Redis Sentinel（1 主 2 从 + 3 Sentinel）、Kafka、Trino、企业 SSO/HR/AuthZ | 分析核心（`console.url`/`gateway.url`）、按需直连 Spark Connect / 企业 JupyterHub / 企业 Airflow |

### 1.1 PostgreSQL 严格库隔离与最小权限

分析网关使用 `flyway_schema_history`，Console 使用 `uqp_schema_history`，Workspace 使用独立库。新建环境必须落实双向隔离，并对应用/发布账号核对 `SELECT current_database(), current_schema(), current_user;`：

```sql
CREATE ROLE uqp_workspace_app LOGIN PASSWORD '<STRONG_WORKSPACE_DB_PASSWORD>';
CREATE DATABASE uqp_workspace OWNER uqp_workspace_app ENCODING 'UTF8';

REVOKE ALL ON DATABASE uqp_gateway FROM PUBLIC, uqp_workspace_app;
REVOKE ALL ON DATABASE trino_rg FROM PUBLIC, uqp_workspace_app;
REVOKE ALL ON DATABASE uqp_workspace FROM PUBLIC, uqp_admin;
GRANT ALL PRIVILEGES ON DATABASE uqp_workspace TO uqp_workspace_app;

\c uqp_workspace
ALTER SCHEMA public OWNER TO uqp_workspace_app;
REVOKE ALL ON SCHEMA public FROM PUBLIC, uqp_admin;
GRANT ALL ON SCHEMA public TO uqp_workspace_app;
```

- **Trino 原生资源组库**（`uqp-console-trino-rg`）：仅授权目标 schema 元数据可见、`resource_groups`/`selectors` 读写行锁、主键序列与 advisory lock。

### 1.2 NetworkPolicy 命名空间入站标签

UQP Service 默认使用 `ClusterIP`，仅向受控来源命名空间打标（出站访问 PG/Kafka/Trino/Redis/企业服务/Spark/Airflow 按现场网络策略放行）：

| 命名空间标签 | 放行目标与端口 | 典型调用方 |
| --- | --- | --- |
| `uqp.io/analytic-client=true` | `uqp-gateway:8443` | 入口 Ingress、BI/Agent、Workspace 命名空间 |
| `uqp.io/console-client=true` | `uqp-console:8443` | 管理入口 / 跳板机、Workspace 命名空间 |
| `uqp.io/monitoring-client=true` | 网关 `9404`、Console `8443`/`8080`、Meter `8081`、Workspace `8080`（开启 Pod TLS 时 `8443`） | Prometheus 命名空间 |
| `uqp.io/workspace-client=true` | `uqp-workspace:8080`（开启 Pod TLS 时 `8443`） | Workspace 对外入口命名空间 |

---

## 2. 配置、凭据、Kafka 与企业集成

### 2.1 分析核心 ConfigMap 与 Secret 清单

在核心命名空间预建 ConfigMap `uqp-production-settings`（变更环境变量或属性后须滚动更新对应工作负载）：

| Key | 必填 | 示例值 | 消费组件 |
| --- | --- | --- | --- |
| `UQP_DB_URL` / `UQP_DB_USER` | 是 | `jdbc:postgresql://pg.corp:5432/uqp_prod?sslmode=verify-full&sslrootcert=/etc/uqp/ca/ca.crt` / `uqp_app` | 网关、Console |
| `UQP_SSO_INTROSPECT_URL` / `UQP_SSO_AUDIENCE` | 是 | `https://sso.corp/oauth2/introspect` / `uqp-gateway` | 网关、Console、Workspace |
| `UQP_HR_URL` / `UQP_AUTHZ_URL` | 是 | `https://hr-api.corp` / `https://authz.corp` | 网关、Console。Workspace 直连 Spark 也使用 `UQP_AUTHZ_URL` |
| `UQP_CONSOLE_ADMINS` | 是 | `100001,100002`（逗号分隔平台管理员工号） | Console |
| `UQP_CONSOLE_SIGN_KID` / `UQP_FORWARD_SIGN_KID` | 是 | `console-k1` / `gw-k1`（对应 `<kid>.key`） | Console / 网关 |
| `UQP_DEFAULT_TRINO_DATASOURCE` | 是 | `10`（默认 Trino 数据源 CID） | 网关 |
| `UQP_USAGE_DAY_OFFSET` | 是 | `+08:00`（网关/Console/Meter 一致） | 全核心组件 |
| `UQP_KAFKA_BOOTSTRAP_SERVERS` / `UQP_KAFKA_GROUP_ID` | 是 | `kafka-1.corp:9093,...` / `uqp-usage-meter-prod`（每环境独立） | 网关、Meter |
| `UQP_KAFKA_TOPICS` | 可选 | `uqp-audit-trino`（默认订阅 `uqp-audit-trino,uqp-audit-adapter`） | Meter |

| K8s 对象（同命名空间） | 类型 | 必填键 | 消费组件与要求 |
| --- | --- | --- | --- |
| `uqp-ca-bundle` | ConfigMap | `ca.crt` | 网关、Console 信任链 |
| `redis-sentinel-auth` / `uqp-redis-secret` | Secret | `password` / `uri` | 中间件统一内网明文 + **单密码**（零 TLS、零多账号 ACL）；`uqp-redis-secret` 仅需 `uri: redis://:<password>@<host>:6379/0` |
| `uqp-postgres-secret` / `uqp-console-trino-rg` | Secret | `password` / `url`,`user`,`password` | UQP 配置库密码 / Trino 原生资源组库连接 |
| `uqp-gateway-tls` / `uqp-console-tls` | Secret | `server.pem` / `tls.crt`,`tls.key` | SAN 覆盖全部访问域名及 `uqp-console.<ns>.svc` |
| `uqp-forward-sign-private` | Secret | `<forward-kid>.key`（RSA-2048） | 仅分析网关；对应 `<forward-kid>.pem` 分发给外部 Trino |
| `uqp-console-sign-private` / `-public` | Secret | `<console-kid>.key` / `.pem` | Console 签发、分析网关校验服务账号 JWT |
| `uqp-console-master-key` | Secret | `active-version`（如 `1`）, `v1.key` | 仅 Console，Base64 32B AES-256-GCM 主密钥，**必须异地加密备份** |
| `uqp-internal-tokens` / `uqp-session-secret` | Secret | `workspace` / `session-key` | 仅将 `workspace` 值独立分发给 Workspace，勿挂载整个核心 Secret |
| `uqp-kafka-gateway` / `uqp-kafka-meter` | Secret | `client.properties` 及证书库 | 挂 `/etc/uqp/kafka`，按生产者/消费者最小 ACL 分配 |

```bash
# 堡垒机生成 RSA 密钥对与 32 字节 AES 主密钥示例
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out gw-k1.key
openssl rsa -in gw-k1.key -pubout -out gw-k1.pem
openssl rand -base64 32 > v1.key
```

### 2.2 公共 Kafka 主题与 ACL

| 主题名 | 建议保留期 | 生产者（WRITE） | 消费者（READ + DESCRIBE） |
| --- | --- | --- | --- |
| `uqp-audit-gateway` | ≥ 7 天 | 分析网关 | 按需授权审计方 |
| `uqp-audit-trino` | ≥ 7 天 | Trino 完成事件 listener | `uqp-usage-meter`、`uqp-usage-archive` |
| `uqp-audit-adapter`（兼容） | 按存量保留 | 历史 Adapter（当前不部署） | 按 Meter 与归档订阅配置 |
| `uqp-spark-stage-cpu`（可选） | ≥ 7 天 | 租户 Spark Driver listener | `uqp-usage-archive` |

> Meter 多副本共用 `UQP_KAFKA_GROUP_ID`，共享配置中应省略 `group.instance.id`，副本数不超过主题分区数。

### 2.3 企业身份、权限中心契约与租户 API

企业集成使用稳定的主账号标识。请先阅读[各入口身份和授权边界](contracts/README.md)，并将[四项 OpenAPI 契约](contracts/enterprise-identity-and-grants.openapi.yaml)交给企业适配团队。服务地址按环境设置，非标准字段和签名可在受信接入层转换。升级前请确认有效令牌内省响应始终返回与配置匹配的 `aud`。

| 外部系统 | UQP 请求 | 期望响应示例 | 缓存、超时与降级 |
| --- | --- | --- | --- |
| **企业 SSO** | `POST <UQP_SSO_INTROSPECT_URL>`（表单 `token=...`） | `{"active":true,"sub":"100861","aud":"uqp-gateway","exp":1893456000}` | 网关默认超时 3s，Console 5s，Workspace 4s；写 PG `uqp_token_map` 复用 `LEAST(12h, exp)`；无效回 `401` |
| **HR 组织** | `GET <UQP_HR_URL>/employees/{account}` | `{"employeeId":"100861","deptPath":["D0","D12","D1203"]}` | 缓存 5m（瞬时失败网关复 1h 快照，Console 部门解析 fail-closed `503`）；`404` 落 `public` |
| **权限角色** | `GET <UQP_AUTHZ_URL>/accounts/{account}/data-roles` | `{"roles":["terminal_reader","bi_analyst"]}` | 缓存 60s；字符串精确匹配 |
| **表授权** | `POST <UQP_AUTHZ_URL>/table-grants`（`{"tables":[{"permissionName":"...","schema":"...","table":"..."}]}`） | `{"grants":[{"permissionName":"...","schema":"...","table":"...","read":["terminal_reader"],"write":[]}]}` | 缓存 60s（上限 200,000）；JOIN 全表通过，缺权 `TABLE_DENIED`，不可达 `503 AUTHZ_UNAVAILABLE` |

- **自动化接入 API（平台管理员）**：`POST /api/v1/tenants`、`POST/PUT /api/v1/tenants/{id}/members`（`PERSON` > 最深 `DEPT` > `public`）、`POST /api/v1/service-accounts`、`POST /api/v1/quota-overrides`（签发租户共享或单账号临时额外并发；首次启用须 V4+，启用后不可降级放行）。

---

<a id="redis-sentinel"></a>

## 3. Redis Sentinel 部署、切主验收与全冷恢复

企业已有现成 Redis 或哨兵集群时直接填 `uqp-redis-secret` 的 `uri`（及 `redisSentinel.masterName`/`nodes`）即可，无需自建。若需同集群自建，[Redis Sentinel Chart](../uqp-platform/deploy/examples/redis-sentinel) 采用 **1 主 2 从 + 3 Sentinel（零 PVC、分布在 3 台节点、`32Gi` 容器 / `maxmemory=12gb` / `noeviction`、`WAIT 1` 副本确认、内网明文 + 单密码、零 TLS 与 ACL）**，按每天 400 万完成事件保留 9 天设计。

### 3.1 极简凭据（仅 1 个密码）

| 用途 | Redis Secret（`redis-sentinel-auth`） | UQP Secret（`uqp-redis-secret`） |
| --- | --- | --- |
| 主从复制、数据读写、Sentinel 通信与查主 | `password`（≥ 16 位强密码） | `uri: redis://:<password>@<Pod-FQDN>:6379/0`（哨兵模式自动复用同一密码） |

### 3.2 首次安装、授权建主与巡检

```bash
set -euo pipefail
: "${CTX:?集群 context}" "${NS:=uqp-prod}" "${REDIS_RELEASE:=uqp-redis}"
SERVER_CHART=uqp-platform/deploy/examples/redis-sentinel
SERVER_VALUES="${SERVER_VALUES:-$SERVER_CHART/values-production.yaml}"

helm --kube-context "$CTX" -n "$NS" lint "$SERVER_CHART" --strict -f "$SERVER_VALUES"
helm --kube-context "$CTX" -n "$NS" install "$REDIS_RELEASE" "$SERVER_CHART" -f "$SERVER_VALUES"

# 1. 核对三个 Sentinel 均指向 0 号 Pod 后，仅向 0 号空库授权一次建主
kubectl --context "$CTX" -n "$NS" exec "pod/${REDIS_RELEASE}-0" -c redis -- sh -ec 'set -C; : > /run/cache/allow-bootstrap'
kubectl --context "$CTX" -n "$NS" rollout status "statefulset/${REDIS_RELEASE}" --timeout=10m

# 2. 巡检：必须退出码 0 且 full_redundancy: true
python3 "$SERVER_CHART/check.py" --context "$CTX" --namespace "$NS" --release "$REDIS_RELEASE" --cluster-domain cluster.local
```

### 3.3 切主演练与迁移对账

- **计划切主验收**：先跑 `check.py` 记录当前主 Pod 及网关/Meter Pod UID；在健康 Sentinel 上执行 `SENTINEL FAILOVER mymaster`（借助容器内 `$REDIS_PASSWORD` 调用 `redis-cli -p 26379`）；三个 Sentinel 收敛到同一新主 `NEW_PRIMARY` 后，经 `bd-cli` 跑通一条真正占并发且有 ≥ 1 ms CPU 的 Trino 业务表查询，确认：① 网关原进程自动重连返回结果；② 新主 `GET uqp:metered:{<RG>}:<QUERY_ID>` 返回 `1`；③ 原 Meter 消费组对应分区 `CURRENT-OFFSET >= N+1`；④ 复跑 `check.py` 通过。
- **从已有 Redis 迁移**：建好目标空库并巡检 → 停新提交、等在途查询结束并记录旧库 7 日日账与 Kafka 截止位点 → 将 `uqp-usage-meter` 缩容至 `0` → 更新 `release.yaml`、`uqp-redis-secret` 及全新 `UQP_KAFKA_GROUP_ID` → 发布 UQP 并恢复 Meter 副本，对账一致后分批放量。

<a id="redis-cold-rebuild"></a>

### 3.4 三份数据全丢冷重建（近 7 日已用清零，配额上限照常生效）

仅确认三节点数据全丢时执行：① 暂停入口与写入并把 `uqp-usage-meter` 缩容至 `0`；② `helm uninstall "$REDIS_RELEASE" --cascade foreground --wait`，用原配置重装建主并通过 `check.py`；③ 对 `UQP_KAFKA_TOPICS` 每个主题在 Kafka 运维机将原 Meter 消费组重置至最新位点：`kafka-consumer-groups.sh --bootstrap-server "$UQP_KAFKA_BOOTSTRAP_SERVERS" --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$UQP_KAFKA_GROUP_ID" --reset-offsets --topic "$TOPIC" --to-latest --execute`；④ 恢复 Meter 副本并用测试查询验证计量闭环后再开放流量。

---

<a id="helm-release"></a>

## 4. 分析核心与工作台 Helm 发布

### 4.1 Chart #1：分析核心发布、独占网关与回滚

在 `uqp-platform/deploy/k8s-production/` 维护完整 `release.yaml`（镜像必须使用不可变 `@sha256:<digest>`）：

```yaml
namespace: uqp-prod
imagePullSecrets: [corp-registry-cred]
images:
  uqp-gateway: registry.corp.internal/uqp/uqp-gateway@sha256:<digest>
  uqp-console: registry.corp.internal/uqp/uqp-console@sha256:<digest>
  uqp-usage-meter: registry.corp.internal/uqp/uqp-usage-meter@sha256:<digest>
redisRequireReplicaAck: true   # 写入前要求至少 1 个从节点确认复制（WAIT 1）
redisSentinel:
  masterName: mymaster
  nodes:
    - uqp-redis-0.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-1.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-2.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
monitoring:                    # 集群装有 Prometheus Operator 时启用
  podMonitor: { enabled: true, consoleTls: { caConfigMap: uqp-ca-bundle, caConfigMapKey: ca.crt } }
  prometheusRule: { enabled: true }
  interval: 30s
  labels: { release: kube-prometheus-stack }
```

```bash
cd uqp-platform/deploy/k8s-production
helm lint ./chart --strict -n "$NS" -f release.yaml
helm template uqp ./chart -n "$NS" -f release.yaml | kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -
helm upgrade --install uqp ./chart --kube-context "$CTX" -n "$NS" -f release.yaml --wait --timeout 40m
# 核对回滚历史或回退：helm history uqp -n "$NS" && helm rollback uqp <REV> -n "$NS" --wait --timeout 40m
```

- **离线 JSON 渲染（GitOps 无 Helm 场景）**：在同目录准备 `release.json` 执行 `python -B render.py release.json --output manifests.yaml`。
- **首次初始化顺序**：Console 启动完成 Flyway 迁移后，依次在 Console 配置「系统运维（允许网段）→ 资源池管理（Trino Engine 与保护上限）→ 数据源管理（CID 与 `permissionName`）→ 租户管理（成员、允许清单与资源组）」。
- **租户独占分析网关（按需）**：在 `release.yaml` 追加 `dedicatedGateways`（仅 `mode: analytic`，指定 `name`、`tenant`、`replicas`、`tlsSecret`、`trustedProxyCidrs`、`clientNamespaceLabels`）发布并验收 `/uqp/readyz` → 在 Console「审批与变更 / 租户管理」登记真实 `endpointUrl` → 双向门禁生效（非本租户连独占入口 `403 TENANT_GATEWAY_MISMATCH`，本租户连共享入口 `403 USE_DEDICATED_GATEWAY`）。下线须**先在 Console 解绑再删配置缩容**。

### 4.2 Chart #2：湖仓工作台独立发布与外部引擎接入

**从共用登录 Cookie 的版本升级**时，先更新 Console，再切换 Workspace。Workspace 改用 `uqp_workspace_session`（`Path=/ws`）并独立签名，用户升级后需重新登录一次。Console 继续使用 `uqp_console_session`（`Path=/`），不再接受旧工作台签发的带 `jti` 的会话。两个入口可以使用同一企业 SSO。各自退出只清除本应用的会话。个人紧急吊销仍对两端生效。

- 保持 Workspace 原有的凭证加密密钥不变。使用派生加密密钥的环境也应保留原来的 `session-key`，避免影响 Redis 中已有凭证的读取。不要在本次升级同时轮换密钥。新环境为两端配置独立密钥。
- 保持外部路由的 `/ws` 前缀，避免浏览器漏发 Cookie。滚动切换期间新旧 Workspace 副本不识别对方的会话，可用蓝绿发布一次切换流量。回退到旧版后需重新登录工作台。
- `console.url` 供后端访问身份、配额等内部接口。`console.publicUrl` 是管理员浏览器可达的 Console 页面。默认 `console.proxyEnabled=false`，有旧客户端依赖同源 `/api/v1/` 时才开启兼容代理。该代理只传递 Console Cookie，不能把 Workspace 登录换成管理权限。
- 验收时用同一浏览器分别登录两端，退出一端并刷新另一端，确认登录互不影响。用只管理其他租户的账号核对当前租户的作业权限和控制台入口，再用纯 Bearer 调用已启用的 `bd-cli` 查询接口。

> **强制顺序**：先确保所有共享与独占分析网关均已升级并验证 `POST /uqp/v1/authorize` 返回 200/403，再升级 Workspace（回退顺序相反）。

```bash
kubectl --context "$CTX" create namespace uqp-workspace
kubectl --context "$CTX" label namespace uqp-workspace uqp.io/console-client=true uqp.io/analytic-client=true
```

在 `uqp-platform/deploy/k8s-workspace-production/` 按 [values.yaml](../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) 预建工作台专用 Secret（数据库 `url`/`user`/`password`、Redis 单键 `uri`、会话 `session-key`、仅含 `workspace` 键的 `console.tokenSecretName`）。集群内网默认免 TLS（`tls.enabled: false`，Pod 监听 HTTP `8080`，**HTTPS/TLS 统一在对外 Ingress `ingress.tls` 终结**；如需调用私有 CA HTTPS 内部接口再按需填 `tls.caConfigMap`），编写 `values.workspace.yaml` 并发布：

```yaml
image: registry.corp.internal/uqp/uqp-workspace@sha256:<digest>
console:
  url: https://uqp-console.uqp-prod.svc.cluster.local:8443
  publicUrl: https://console.corp.internal/ui/
  proxyEnabled: false
gateway:
  url: https://uqp-gateway.uqp-prod.svc.cluster.local:8443
sso:
  introspectUrl: https://sso.corp.internal/oauth2/introspect
security:
  cliQueriesEnabled: true      # 启用 bd-cli / 智能体跨端保存时开启（默认 false）
governance:
  requireDdlApproval: true     # 生产库表变更（含 Iceberg）必须审批（沙箱前缀直通）
  requireEtlApproval: true     # 生产写表 ETL 发布必须审批并绑定 OAuth2 服务主体
  exportFreeRowLimit: 1000     # 结果直出免审批行数上限（0 表示全量审批）
  enforceSoD: true             # 职责分离：禁止自申自批
  approvalTtlHours: 24         # 审批票据有效期（小时）
  sandboxSchemas: "sandbox,tmp,temp,dev"
```

```bash
cd uqp-platform/deploy/k8s-workspace-production
helm lint ./chart --strict -n uqp-workspace -f values.workspace.yaml
helm template uqp-workspace ./chart -n uqp-workspace -f values.workspace.yaml | kubectl --context "$CTX" -n uqp-workspace apply --dry-run=server -f -
helm upgrade --install uqp-workspace ./chart --kube-context "$CTX" -n uqp-workspace -f values.workspace.yaml --wait
```

- **接入 Spark Connect**：在 `values.workspace.yaml` 配置 `sparkConnect.url`、`sparkConnect.tokenSecretName`（键 `token`）、`authz.url` 与 `sparkConnect.catalogPermissions`（与网关 `permissionName` 完全一致），并双验有权/无权表。
- **接入企业 Airflow 3.4.1**：按 [Workspace Helm 部署说明](../uqp-platform/deploy/k8s-workspace-production/chart/README.md) 配置受控 HTTPS 地址、API 身份与执行器。仅配置 API 地址不会产生周期 DAG，共享托管（`airflow.hostedDags=true`）与企业 Git（`gitRelease.enabled=true`）二选一；任务使用租户服务主体，禁止透传个人令牌和会话。注意托管同步器强制通过 HTTPS 回调 `/ws/api/v1/internal/etl/hosted/releases`，若 Workspace 使用默认内网 HTTP `8080`，同步器应经由对外 HTTPS Ingress 访问（或显式开启 `tls.enabled: true` 切为 Pod HTTPS `8443`）。
- **平台内置审批与可选 OA 回调**：Workspace 启动时自动执行 `V5__principals_and_approvals.sql`、`V6__git_etl_releases.sql`、`V7__quality_observations.sql` 与 `V8__job_repair.sql` 迁移（对应表 `ws_principal`、`ws_approval`、`ws_quality_observation`、`ws_job_repair`）。默认使用[平台内置审批](contracts/README.md#built-in-approvals)，无需部署独立审批服务；若现场需对接企业 OA，可在 `governance.oaWebhookUrl` / `oaWebhookSecretName` 配置（Secret 键 `webhook-secret`），由 OA 携带 `X-Uqp-Signature: sha256=<hex>` 回调 `POST /ws/api/v1/approvals/oa-callback`。

<a id="jupyterhub-integration"></a>

### 接入企业 JupyterHub（同源 OAuth2/OIDC 多账号隔离）

生产环境默认推荐使用 **JupyterHub 模式（`jupyter.mode: "hub"`）**，由 JupyterHub（如 Zero-to-JupyterHub on K8s）对接与 UQP 完全相同的企业 OAuth2/OIDC 账号体系，每个登录用户按主账号（`sub`）拥有独立 KubeSpawner 容器与 PVC，互不干扰。

1. **JupyterHub 侧配置（Zero-to-JupyterHub `values.yaml` 关键片段）**：
   - 将 `GenericOAuthenticator.username_claim` 对齐为 UQP 令牌内省/OIDC 返回的主账号 `sub`，确保浏览器跳转 `${publicUrl}/user/${account}/lab` 时由企业 SSO 自动单点免登。
   - 为 Workspace 分配独立服务账号 `uqp-workspace` 及最小权限 RBAC 角色（`admin:users` 用于首次使用自动建档、`servers` 用于按账号启停容器、`access:servers` 用于代理内核 REST 与 WebSocket）：

```yaml
hub:
  config:
    JupyterHub:
      authenticator_class: generic-oauth
    GenericOAuthenticator:
      client_id: "jupyterhub"
      client_secret: "<OIDC_CLIENT_SECRET>"
      oauth_callback_url: "https://jupyter.corp.internal/hub/oauth_callback"
      authorize_url: "https://idp.corp.internal/oauth2/authorize"
      token_url: "https://idp.corp.internal/oauth2/token"
      userdata_url: "https://idp.corp.internal/oauth2/userinfo"
      username_claim: "sub"                 # 必须与 UQP 的主账号 sub 严格一致
      scope: ["openid", "profile", "email"]
      allow_all: true
  services:
    uqp-workspace:
      api_token: "<STRONG_64HEX_TOKEN>"     # 与 Chart #2 Secret（键 token）保持一致
  loadRoles:
    uqp-workspace-controller:
      scopes:
        - "admin:users"                     # 首次启动时自动登记未登录过的企业账号
        - "servers"                         # 按当前用户账号启停 KubeSpawner 个人容器
        - "access:servers"                  # 访问该用户 /api/kernels、/api/contents 与 WebSocket
      services:
        - "uqp-workspace"
singleuser:
  image:
    name: registry.corp.internal/uqp/jupyter-pyspark   # 预装 PySpark 4.0.5 与 trino 客户端
    tag: "4.0.5"
  extraEnv:
    UQP_GATEWAY_URL: "https://gateway.corp.internal"
    UQP_SPARK_CONNECT_URL: "sc://spark-connect.uqp-etl.svc.cluster.local:15002"
```

2. **Workspace Chart #2 侧配置**（NetworkPolicy 已默认放行 JupyterHub `8000` / `443` / `8888` 出站端口）：
   - 在 `uqp-workspace` 命名空间预建 Secret `ws-jupyter-token`（单键 `token` 填入上面的 `api_token`）；
   - 在 `values.workspace.yaml` 追加以下 4 行并滚动更新即可消除前端「尚未配置真实 Jupyter 服务」提示：

```yaml
jupyter:
  mode: "hub"
  url: "http://proxy-public.jupyterhub.svc.cluster.local:8000"   # 集群内 JupyterHub Proxy 地址（或 HTTPS Ingress）
  publicUrl: "https://jupyter.corp.internal"                      # 浏览器可达地址（新窗口按 /user/<account>/lab 打开）
  tokenSecretName: "ws-jupyter-token"                             # 键名固定为 token
```

3. **运行与验收要点**：首次进入的账号若尚未登录过 JupyterHub，页面会显示「未开通（首次启动自动建号）」；点击「启动我的实例」后 Workspace 自动调用 `POST /hub/api/users/{account}` 与 `/server` 异步拉起个人容器并自动轮询就绪态。上线前用两个不同企业账号（如 `alice`、`bob`）分别启停容器与执行 Python 代码，确认容器名、工作文件与内核彼此完全隔离。

<a id="git-airflow3"></a>

### 可选接入企业 Git 与 Airflow 3.4.1

**当前交付边界**。默认 `gitRelease.enabled: false`，保留原有手动调度路径。企业 Git 由现场实现 [GitReviewAdapter](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitReviewAdapter.java)。没有内置的企业接口地址、Git 凭据或推送脚本。启用配置但未安装适配器时，仓库查询返回 `connected=false`，提交返回 `503 GIT_REVIEW_NOT_CONFIGURED`，不创建发布单。启用开关会切换整个 Workspace 实例的 ETL 发布和作业运行入口，原有本地审批不能代替 Git 发布。请先核对各租户仓库及存量作业的迁移安排。

**1. 准备仓库与调度环境**

- 在企业 Git 将目标分支设为受保护分支。按仓库和目录强制指定成员审核，禁止申请人自审、服务账号直推和绕过审核。审批通过后提交内容如有变化，须重新审核。限制仓库、Airflow 元数据库与日志读者，生成的 Python 文件含可还原的 SQL，Base64 只提供编码。
- 每个仓库在共享 Airflow 3 中预配 [DAG Bundle](https://airflow.apache.org/docs/apache-airflow/3.4.1/administration-and-deployment/dag-bundles.html)，跟踪受保护分支，扫描范围包含发布目录。Workspace 不会替 Airflow 注册仓库。每个作业一个 Python 文件，由 [GitDagFile](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitDagFile.java) 生成。新建 DAG 默认不暂停，已有暂停状态保持不变。
- 现场须提供 `runnerDagId` 指向的执行 DAG，并安装支持 [TriggerDagRunOperator](https://airflow.apache.org/docs/apache-airflow-providers-standard/stable/_api/airflow/providers/standard/operators/trigger_dagrun/index.html) 的标准 Provider。生成的作业 DAG 传递冻结的 `tenant`、`jobId`、`servicePrincipalId`、`servicePrincipalClientId`、`tasks`、`approvalId`、`payloadSha256` 与运行标识。执行 DAG 负责租户服务身份映射和原生 Kubernetes Spark 等实际计算。限制直接触发执行 DAG 的权限，避免任意用户传入自定义 SQL。调度不需要个人令牌。

**2. 实现一个 Java 服务提供者**

| 方法 | 现场实现与返回值 |
| --- | --- |
| `submit` | 用服务凭据将给定 UTF-8 文件提交到 `uqp/<approvalId>`，推送后创建合并请求并通知 `reviewerIds`。返回 `Review(commitSha, number, url)`，使用完整小写提交哈希、正整数单号与 HTTPS 地址。按仓库和来源分支去重，重试时核对文件内容并复用原单 |
| `inspect` | 核实仓库、源分支、目标分支、提交、文件原文和独立审核人。返回 `Decision(state, mergeSha, reviewer)`。允许 `REVIEWING`、`CLOSED` 和 `MERGED`，仅确认合并时返回完整合并哈希与审核人账号。结果不明应抛异常，避免写入令牌、SQL 或原始响应 |

实现类需线程安全。将实现类全名写入实现模块的 `src/main/resources/META-INF/services/io.uqp.workspace.domain.governance.GitReviewAdapter`，让该模块随 Workspace 一起打包。也可直接在 Workspace 模块实现并注册。启动时通过 `ServiceLoader` 加载，存在多个实现会拒绝启动。Git 端点、凭据和超时由实现管理。标准 Git 可完成提交与推送，合并请求、通知和审核证据由企业平台提供。

**3. 配置工作台**

在工作台所在命名空间预建专用 Secret。键 `airflow-token` 为 Airflow 3 服务令牌，键 `config-json` 可参考下列示例。两个键分别注入 `UQP_AIRFLOW3_TOKEN` 与 `UQP_GIT_RELEASE_CONFIG`。不要把令牌写入 values 或 Git。

```json
{
  "airflowUrl": "https://airflow.example.internal",
  "repositories": [
    {
      "id": "sales-orders", "label": "销售订单", "tenant": "sales",
      "project": "data/sales-dags", "branch": "main", "root": "dags/orders",
      "bundle": "sales-dags", "runnerDagId": "enterprise_etl_runner",
      "reviewers": ["sales-lead", "warehouse-reviewer"]
    }
  ]
}
```

每个范围使用全局唯一的 `id`。`project` 是 Git 适配器识别的仓库标识。`root` 为仓库内的相对目录。用户可选本租户的范围和下级目录。嵌套目录单独配置审核人时须选择对应的更具体范围。已发布作业固定仓库、分支与文件路径，避免在两个位置同时调度。

```yaml
gitRelease:
  enabled: true
  secretName: uqp-workspace-git-release
```

启动时由 V6 迁移扩展 `ws_approval` 和 `ws_job_run`。启用后检查 `GET /ws/api/v1/etl/repositories?jobId=<id>`。通过作业页提交，或向 `POST /ws/api/v1/approvals` 传入 `kind=ETL_RELEASE` 和含 `jobId`、`servicePrincipalId`、`repositoryId`、`directory` 的 `payload`。自上次同步结束约 30 秒后自动复查审核与运行状态，也可调用 `POST /ws/api/v1/approvals/{id}/sync` 同步原单。提交失败仅由原申请人手动重试。首次联调可用无定时计划的作业，按[发布状态与权限边界](design.md#42-企业-airflow-接入规范与分阶段路线)核实拒绝自审、合并、版本加载和手动运行。

---

<a id="usage-archive"></a>

## 5. 可选：历史用量归档（Kafka → Iceberg）与补录

需要长期保留查询用量账单时，在核心 Chart `release.yaml` 开启 `archive.enabled: true` 并填入 `archive.image` 摘要（Spark 4.0.5 / Scala 2.13 / Iceberg 1.10.2），每 5 分钟幂等合并至 Iceberg 明细表（按 `(source_id, engine, query_id)` 去重，值冲突则中止批次保护原账）。

1. **构建镜像**：在 `uqp-platform/deploy/usage-archive/` 执行 `python build_image.py --tag uqp-usage-archive:site --cache /var/cache/uqp-archive-jars`。
2. **准备 K8s 对象**：ConfigMap `uqp-usage-archive-settings`（`ARCHIVE_SOURCE_ID`、`ARCHIVE_TABLE`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`）、Secret `uqp-usage-archive-s3`（`access-key`/`secret-key`）、Secret `uqp-usage-archive-config`（`spark-defaults.conf` 配置 HMS + Iceberg `S3FileIO` + Hadoop S3A，`kafka-security.json`）。
3. **S3A Checkpoint 验收**：CronJob 默认使用 `AbortableStreamBasedCheckpointFileManager`；自建对象存储若对目录 HEAD 返回 `application/x-directory` 需改用兼容桶或 HDFS，上线前用同一持久 checkpoint 连续跑 3 次验证增量与空跑。
4. **独立 S3 收据与灾难补录（可选）**：部署 [收据接收器](../uqp-platform/deploy/usage-archive/receipts/k8s.yaml)（`POST /v1/receipts/trino` 与 `POST /v1/receipts/adapter`）并配 Trino HTTP listener 写 S3；历史离线补录用 `usage_archive.py reconcile --source-id ... --table ... --input s3a://...`，近期在线配额补录将 Meter `UQP_KAFKA_TOPICS` 追加受限主题 `uqp-usage-recovery` 并投递核验 JSONL。
5. **可选 Spark 在线 Stage CPU**：设 `archive.stageCPU.enabled: true`，用 [build.py](../uqp-platform/uqp-spark-stage-listener/build.py) 编译 `io.uqp.spark.StageCpuListener` 挂入租户 Spark Driver 并配置 `UQP_STAGE_CPU_TABLE`、`UQP_STAGE_CPU_CHECKPOINT`、`UQP_STAGE_CPU_TOPIC`。历史引擎补录脚本（`clickhouse-profile.sql`、`doris-profile.sql`、`mysql-profile.sql`、`spark-stage-cpu-history.sql`）均保留在 [usage-archive/](../uqp-platform/deploy/usage-archive/)。

---

<a id="key-rotation"></a>

## 6. 监控告警、密钥轮换、源码构建与上线清单

### 6.1 默认容器规格、核心告警与高频排障

| 工作负载 | 默认 CPU (req/lim) | 默认内存 (req=lim) | 默认 JVM | 核心告警（[monitoring.yaml](../uqp-platform/deploy/k8s-production/chart/templates/monitoring.yaml)） |
| --- | --- | --- | --- | --- |
| `uqp-gateway` | `2` / `4` | `4Gi` | 堆 `55%`、Direct `384m` | `UqpPodScrapeDown`、`UqpGatewayConfigReloadFailing`、`UqpGatewaySlotBypassed`、`UqpGatewayAuditDropped` |
| `uqp-console` | `500m` / `2` | `1Gi` | 堆 `55%`、Direct `128m` | `UqpConsoleDatabaseDown`、`UqpDeliveryPendingApprovalsStale` |
| `uqp-usage-meter` | `500m` / `1` | `1Gi` | 堆 `55%`、Direct `128m` | `UqpUsageMeterLagHigh`（>30s）、`UqpUsageMeterRedisRetries` |

| 报错现象 | 根因与定位方向 |
| --- | --- |
| `403 SOURCE_NOT_ALLOWED` | 来源 IP 不在 Console「入口允许网段」，或反代 CIDR 未写入 Helm `trustedProxyCidrs` |
| `403 TENANT_GATEWAY_MISMATCH` / `USE_DEDICATED_GATEWAY` | 租户连错共享/独占网关，按响应 `dedicatedUrl` 切流或核对 `uqp_tenant_gateway` |
| `403 TABLE_DENIED` / `503 AUTHZ_UNAVAILABLE` | 权限中心缺对应 `permissionName` 授权或超时；在 Console 核对工号、数据角色与 `permissionName` |
| `429` / `503`（Redis 相关） | `429` 查 Console「用量审计」并发/配额；`503` 查 Redis 主库与健康副本（`WAIT 1`） |

### 6.2 零停机密钥轮换与备份回滚闸门

| 密钥对象 | 双阶段零停机轮换顺序 |
| --- | --- |
| **转发签名密钥**（`uqp-forward-sign-*`） | ① 外部 Trino 追加新公钥并确认加载 → ② 更新私钥 Secret 与 `UQP_FORWARD_SIGN_KID` 滚动网关 → ③ 旧 JWT 过期后删旧公钥 |
| **Console JWT 密钥**（`uqp-console-sign-*`） | ① 新公钥写入 `uqp-console-sign-public`（网关 30s 重载）→ ② 切 `UQP_CONSOLE_SIGN_KID` 滚动 Console → ③ 旧服务账号 Token 全部到期/换发后删旧公钥 |
| **Console AES 主密钥**（`uqp-console-master-key`） | ① 追加 `v2.key` 保留 `v1.key` 验证可读 → ② 设 `active-version=2` 滚动 Console → ③ 重加密数据源凭据并异地备份 `v2.key` 后归档 `v1.key` |
| **Spark Connect 凭据** | 轮换 Workspace 专用 Secret 并滚动更新验证，确认无旧凭据任务后撤销旧值 |

- **必备份三件套**：UQP 配置库 PG、`uqp-console-master-key` 全历史版本、当前生效的 `release.yaml` 与镜像 `@sha256` 清单。
- **回滚闸门**：确认目标版本兼容当前 PG Flyway schema 与 Redis 协议；已启用的租户临时额外并发先撤销并等在途查询结束。

### 6.3 从源码构建发布产物

```bash
# 从仓库根目录构建核心三镜像 + Workspace 镜像
./uqp-platform/deploy/k8s-local/scripts/build.sh --only gateway,console,meter,workspace --tag "${RELEASE_TAG:?镜像标签}"

# 独立构建 bd-cli 可执行包（JDK 25，输出 Java 11 字节码 JAR）
mvn -B -f uqp-platform/pom.xml -pl bd-cli -am clean package
```

<a id="go-live-checklist"></a>

### 6.4 上线前 10 项放量验收清单

```sh
# 获准终端只读连通冒烟（仅验证链路连通，业务验收须另跑真实表正反例）
bd-cli --server "https://${UQP_GATEWAY_HOST:?}" --catalog "${UQP_SMOKE_CATALOG:?}" --read-only --client-tags release-smoke --output-format TSV --execute 'SELECT 1'
```

| # | 验收项 | 通过标准 |
| --- | --- | --- |
| 1 | 工作负载与自建 Redis | 核心 3 Deployment、Workspace 及独占网关均 Ready；探针 200；`check.py` 返回 `full_redundancy=true` |
| 2 | 网络隔离 | 未打标签命名空间无法访问网关/Console/Workspace；普通 Pod 无法直连 Trino/Spark Connect |
| 3 | 真实数据访问 | 按已登记 Trino Catalog（含外部库 Catalog）核对业务表返回行与后端 `queryId` |
| 4 | 企业工号与表权限 | 有权放行、无权 `TABLE_DENIED`、未归属工号落 `public`、按人吊销按期生效 |
| 5 | 工作台协作与作业授权 | 本人保存与复用查询，无权用户不能借链接查表；作业运行与脱敏日志按各自 ACL 校验 |
| 6 | 独占网关双向门禁（若启用） | 非本租户返 `403 TENANT_GATEWAY_MISMATCH`，本租户连共享入口返 `403 USE_DEDICATED_GATEWAY` |
| 7 | 跨副本翻页与切主恢复 | 多页结果跨网关副本翻页无丢行；Redis 切主后准入与 Meter 计量自动恢复 |
| 8 | 计量与审计闭环 | 同一 `queryId` 对齐引擎终态、Kafka 事件、Redis 1d/7d 计数与 Iceberg 归档（若启用） |
| 9 | 监控与告警（若启用） | Prometheus 抓取正常，关键规则已加载无误报 |
| 10 | 容量压测 | 按高峰并发与行宽核对排队时间、延迟、错误率与资源水位后分批放量 |
