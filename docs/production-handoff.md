# UQP 企业生产部署交接手册（面向企业内部 Agent / 运维交付团队）

> **交接对象**：企业内部负责生产上线、企业系统对接与日常运维的 AI Agent / 平台运维工程师。
> **交付分支**：`feature/databricks-sql-editor`（随本文件所在提交一并交付）。

---

## 1. 架构全貌与必须死守的 8 条红线

UQP 采用 **All-in-Trino 查询面 + Spark/Airflow ETL 工程面解耦** 与 **双 Helm Chart / 双数据库 / 双会话物理隔离** 架构：

```mermaid
flowchart LR
  subgraph Entry["外部统一入口 (HTTPS 在 Ingress 终结)"]
    ING_GW["Gateway Ingress (HTTPS)"]
    ING_CON["Console Ingress (HTTPS)"]
    ING_WS["Workspace Ingress (HTTPS)"]
    CLI["bd-cli / BI / 内部 Agent"]
  end

  subgraph Core["Chart #1: 分析核心 (ns: uqp-prod)"]
    GW["uqp-gateway (HTTPS 8443 / 指标 9404)"]
    CON["uqp-console (HTTPS 8443 或 HTTP 8080)"]
    MTR["uqp-usage-meter (HTTP 8081)"]
    PG_CORE[("PG: uqp_gateway + trino_rg")]
    REDIS_CORE[("Redis 哨兵 (内网明文单密码 db0)")]
    KAFKA[("Kafka: uqp-audit-gateway / trino")]
  end

  subgraph WB["Chart #2: 湖仓工作台 (ns: uqp-workspace)"]
    WS["uqp-workspace (默认内网 HTTP 8080)"]
    PG_WS[("独立 PG: uqp_workspace (Flyway V1-V10)")]
    REDIS_WS[("独立 Redis DB / 实例 (明文单密码 db1)")]
  end

  subgraph Corp["企业基础设施与计算调度"]
    SSO["企业 OAuth2 / OIDC + Introspect"]
    HR["企业 HR 组织接口"]
    AUTHZ["企业权限中心 (角色 & 表授权)"]
    TRINO["企业 Trino 集群 (挂外部库 Catalog)"]
    SPARK["Spark Connect / Spark on K8s"]
    AF["企业 Airflow 3.4.1"]
    JUP["JupyterHub"]
  end

  CLI --> ING_GW
  ING_GW --> GW
  ING_CON --> CON
  ING_WS --> WS

  GW --> TRINO
  GW --> PG_CORE
  GW --> REDIS_CORE
  GW --> KAFKA
  TRINO -.-> KAFKA
  KAFKA --> MTR
  MTR --> REDIS_CORE
  CON --> PG_CORE
  CON -.-> GW

  WS -->|"内部只读 Token"| CON
  WS -->|"Trino SQL + 表预检"| GW
  WS --> PG_WS
  WS --> REDIS_WS
  WS -->|"直连 ETL (同源 TableAuthorizer)"| SPARK
  WS --> AF
  WS --> JUP

  GW --> SSO
  GW --> HR
  GW --> AUTHZ
  CON --> SSO
  CON --> HR
  WS --> SSO
  WS --> AUTHZ
```

### 接手 Agent 严禁违反的 8 条红线（Guardrails）

1. **双平面物理隔离不可打破**：Chart #1（`k8s-production`）仅部署 `uqp-gateway` / `uqp-console` / `uqp-usage-meter`；Chart #2（`k8s-workspace-production`）独立部署 `uqp-workspace`。Workspace 严禁连接 `uqp_gateway` / `trino_rg`，严禁挂载任何 Chart #1 Secret（Chart 模板与 Schema 已内置 17 个核心 Secret 黑名单校验）。
2. **极简中间件协议（已拍板定型）**：
   - 严禁重新引入独立 `uqp-redis-client` 模块（三端均已直连标准 `jedis:5.2.0`）。
   - Redis 统一走 **内网明文 TCP + 单密码**（`redis://:<password>@<host>:6379/<db>`），**不要**开启 `rediss://`、不要挂 Redis CA、不要配置 4 密码多用户 ACL。
   - 对外 HTTPS 在 **Ingress 终结**；Chart #2 默认 `tls.enabled: false`（Pod 监听明文 HTTP `8080`），仅当现场要求集群内 mTLS/Pod HTTPS 时才显式设为 `true`（Service/Ingress 端口会自动切至 `8443`）。
3. **All-in-Trino 查询面**：分析师 SQL、BI、`bd-cli` 全部走 Trino 语法经 `uqp-gateway` 执行（外部 MySQL/Doris/ClickHouse 统一挂载为 Trino Catalog）。旧版 Serving Gateway、DB Proxy、Spark Proxy 已退役，**不要**部署或恢复。
4. **不可变镜像摘要**：两套生产 Helm Chart 均强校验镜像为 `registry/repo@sha256:<64位小写hex>`，禁止使用 `:latest` 或可变 tag。
5. **共享表授权字节码一致**：`uqp-workspace` 与 `uqp-gateway-plugin` 必须随同一次构建发布，确保 `io.uqp.authorization.TableAuthorizer` 逻辑完全一致；同一张湖仓表在 Trino 数据源与 Workspace `sparkConnect.catalogPermissions` 必须使用同一个 `permissionName`。
6. **Airflow 零个人凭据**：严禁向 Airflow 透传个人 SSO Token、浏览器 Cookie 或在生产设置 `UQP_AIRFLOW_DEMO_CALLBACK_URL`。已发布作业一律按租户 `SERVICE_PRINCIPAL` 执行。
7. **发布模式互斥**：Workspace 的 `airflow.hostedDags`（共享托管快照）与 `gitRelease.enabled`（企业 Git 审核发布）严格互斥，只能二选一（默认均关闭，使用内置审批手动执行）。
8. **审批与认证安全**：生产环境 `sso.allowTokenLogin` 与 `security.cliQueriesEnabled` 按需显式开启（默认均 `false`）；三端 `UQP_SSO_AUDIENCE` 必须一致且企业内省响应必须返回匹配 `aud`；`governance.enforceSoD` 保持 `true` 禁止自申自批。

---

## 2. 企业侧需补齐的对接契约与输入清单

请企业内部 Agent 先向对应团队收集以下参数，并在测试环境完成四项 HTTP 契约联调（OpenAPI 3.0.3 规范见 [enterprise-identity-and-grants.openapi.yaml](contracts/enterprise-identity-and-grants.openapi.yaml)，详细说明见 [企业接入边界](contracts/README.md)）：

### 2.1 企业身份、组织与权限中心（必填）

| 外部接口 | UQP 配置项 | 请求格式 | 期望返回关键字段 | 容错与安全要求 |
| --- | --- | --- | --- | --- |
| **OAuth2 令牌内省** | `UQP_SSO_INTROSPECT_URL`、`UQP_SSO_AUDIENCE`（三端一致，默认 `uqp-gateway`） | `POST` 表单 `token=<access_token>` | `{"active":true,"sub":"<稳定主账号>","aud":"uqp-gateway","exp":<epoch>}` | 必须返回匹配 `aud`（缺 `aud` 三端均拒绝）；无效返回 `active=false` |
| **浏览器 OIDC 登录** | Chart #1 `consoleOidc.*`；Chart #2 `sso.oidc.*` | 标准 Authorization Code + PKCE (`S256`) | `id_token` + `/userinfo` | Console 回调 `/api/v1/auth/oidc/callback`；Workspace 回调 `/ws/api/v1/auth/oidc/callback`，两端分别注册 Client |
| **HR 部门路径** | `UQP_HR_URL`（Gateway & Console） | `GET /employees/{account}` | `{"employeeId":"...","deptPath":["D0","D12","D1203"]}` | `deptPath` 须为非空字符串数组（从根到叶）；`404` 归入 `public`；Console 不可达 fail-closed `503` |
| **账号数据角色** | `UQP_AUTHZ_URL`（Gateway、Console、Workspace Spark） | `GET /accounts/{account}/data-roles` | `{"roles":["sales_reader","bi_analyst"]}` | 精确字符串匹配；缓存 60s；缺 `roles` 拒绝 |
| **表级读写授权** | 同 `UQP_AUTHZ_URL` | `POST /table-grants`（`{"tables":[{"permissionName","schema","table"}]}`） | `{"grants":[{"permissionName","schema","table","read":[...],"write":[...]}]}` | 写权不隐含读权；JOIN 全表通过；缺项或不可达 fail-closed `403`/`503` |

> 若企业现有 SSO/HR/AuthZ 协议字段或签名方式不同，**不要魔改 UQP 三端客户端**，建议在企业内网前置一层轻量 HTTP 适配代理按上述 OpenAPI 契约转换即可。

### 2.2 企业计算、调度与可选扩展（按启用项对接）

| 企业系统 | 接入要点 | 参考文档 / 代码入口 |
| --- | --- | --- |
| **企业 Trino 集群** | ① 安装网关转发公钥 `<forward-kid>.pem` 验签转发 JWT；② 开放 `trino_rg` 原生资源组库最小权限账号给 Console；③ 配置 Trino Event Listener 投递查询完成事件至 Kafka `uqp-audit-trino` | [生产部署手册](deploy.md) |
| **Spark Connect（可选）** | Workspace `values.yaml` 填 `sparkConnect.url`、`tokenSecretName`（键 `token`）、`catalogPermissions` 与 `authz.url`；无需经过 Trino Gateway | [values.yaml](../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) |
| **Airflow 3.4.1（可选）** | 仅填 `airflow.url` + `authSecretName` 即可接通 `/api/v2/*` 状态查询、作业触发、**存量外部 Airflow 3 DAG 发现与单租户纳管**（`airflow.allowExternalDagBinding`，默认 `true`）及 **Airflow 3 原生区间补数**（`/api/v2/backfills`）；如需周期/数据资产驱动调度，在 **共享托管（`airflow.hostedDags=true`）** 与 **企业 Git 发布（`gitRelease.enabled=true`）** 二选一。**推荐自建 Airflow 3.4.1 采用零 Sidecar 两文件方案**：将 `integrations/airflow/uqp_dag_factory.py` 放入 `dags/`（按 `ETag` 304 增量拉取并自动生成按作业隔离的动态 DAG，统一承载手动/定时/Asset/补数 4 类运行）且将 `integrations/airflow/uqp_listener.py` 放入 `plugins/`（实时推送 `DAG_RUN`/`TASK_INSTANCE` 状态到 `/ws/api/v1/internal/etl/events`，Workspace 60s 兜底对账）。作业全链路支持 Airflow 3 原生 **Asset 表更新触发（`TABLE_UPDATE` / `AssetOrTimeSchedule` + `EmptyOperator(outlets=...)`，URI 强制租户隔离为 `uqp://<tenant>/table/<fqn>`）**、`maxConcurrentRuns`（`max_active_runs`）、`parameters`（原生 `DAG(params=...)` + 安全字面量/数值绑定）、`notifications`（经 `UQP_OUTBOUND_ALLOWLIST` SSRF 校验的 Webhook 告警）与 `durationThresholdSec`（多副本幂等耗时预警）。注意 Factory/Listener 回调强制 HTTPS：若 Chart #2 用默认内网 HTTP `8080`，应指向 Workspace HTTPS Ingress（或开启 `tls.enabled=true`） | [chart/README.md](../uqp-platform/deploy/k8s-workspace-production/chart/README.md) · [Airflow 集成说明](../integrations/airflow/README.md) |
| **企业 JupyterHub（推荐，可选）** | 对接与 UQP 同源企业 OAuth2/OIDC 账号体系（`username_claim: sub`）的 Zero-to-JupyterHub 服务；配置独立服务 Token + RBAC 角色（`admin:users`、`servers`、`access:servers`）并在 Chart #2 填 `jupyter.mode="hub"`、`url`、`publicUrl`、`tokenSecretName`（键 `token`），自动按登录账号建号并隔离个人容器 | [JupyterHub 同源对接蓝图](deploy.md#jupyterhub-integration) |
| **企业 Git 审核（Git 模式必填）** | 实现 Java SPI `io.uqp.workspace.domain.governance.GitReviewAdapter` 并通过 `META-INF/services/` 随 Workspace 打包 | [GitReviewAdapter.java](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitReviewAdapter.java) |
| **企业 OA 审批联动（可选）** | Workspace 默认使用平台内置审批（`#/approvals`）；若需联动企业 OA，配 `governance.oaWebhookUrl` + 独立 Secret `oaWebhookSecretName`（键 `webhook-secret`），OA 携 `X-Uqp-Signature: sha256=<hex>` 回调 `POST /ws/api/v1/approvals/oa-callback` | [生产部署手册](deploy.md) |
| **历史用量归档（可选）** | Chart #1 开启 `archive.enabled=true`，每 5 分钟由 Spark/Iceberg CronJob 幂等合并 Kafka `uqp-audit-trino` 至 Iceberg 账单表 | [deploy/usage-archive](../uqp-platform/deploy/usage-archive) |

---

## 3. 生产发布执行 SOP（严格按序推进）

### Phase 0：在企业内网构建并推送不可变镜像与 `bd-cli`

```bash
# 1. 从仓库根目录构建核心三镜像 + Workspace 镜像（已内置 pnpm 前端打包与单测）
./uqp-platform/deploy/k8s-local/scripts/build.sh \
  --only gateway,console,meter,workspace \
  --tag "${RELEASE_TAG:?如 20261215-rc1}"

# 2. 推送至企业镜像仓库并记录 4 个不可变 @sha256:<digest>
#    uqp-gateway / uqp-console / uqp-usage-meter / uqp-workspace

# 3. 独立构建终端工具 bd-cli（JDK 25 编译，产出 Java 11 字节码 JAR）
mvn -B -f uqp-platform/pom.xml -pl bd-cli -am clean package
```

**闸门校验**：确认 `uqp-workspace` 与 `uqp-gateway-plugin/target/plugin-libs/uqp-authorization-*.jar` 中的 `io/uqp/authorization/TableAuthorizer.class` 字节一致，且 `plugin-libs/` 不含 `uqp-redis-client`。

---

### Phase 1：基础中间件与数据库物理隔离

1. **PostgreSQL 物理隔离建库**（核心库 `uqp_gateway` + `trino_rg`，工作台独立库 `uqp_workspace`）：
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
2. **Redis 哨兵（内网明文 + 单密码）**：
   - 若复用企业现成 Redis / 哨兵，直接准备单密码连接串（核心用 `db 0`，Workspace 建议独立实例或 `db 1`）。
   - 若同集群自建，使用 [Redis Sentinel Chart](../uqp-platform/deploy/examples/redis-sentinel)（预建 Secret `redis-sentinel-auth` 单键 `password` ≥ 16 位），建主后运行 `check.py` 确认 `full_redundancy=true`。
3. **Kafka 主题与最小 ACL**：建 `uqp-audit-gateway` 与 `uqp-audit-trino`（保留 ≥ 7 天、单条 ≤ 5 MiB）；Gateway 仅授 `WRITE`，Meter 仅授 `READ + DESCRIBE`。

---

### Phase 2：部署 Chart #1 分析核心（`uqp-prod`）

1. **预建 ConfigMap 与 Secrets（命名空间 `uqp-prod`）**：
   - ConfigMap `uqp-production-settings`：`UQP_DB_URL`、`UQP_DB_USER`、`UQP_SSO_INTROSPECT_URL`、`UQP_SSO_AUDIENCE`、`UQP_HR_URL`、`UQP_AUTHZ_URL`、`UQP_CONSOLE_ADMINS`、`UQP_CONSOLE_SIGN_KID`、`UQP_FORWARD_SIGN_KID`、`UQP_DEFAULT_TRINO_DATASOURCE`、`UQP_USAGE_DAY_OFFSET`（`+08:00`）、`UQP_KAFKA_BOOTSTRAP_SERVERS`、`UQP_KAFKA_GROUP_ID`。
   - ConfigMap `uqp-ca-bundle`（键 `ca.crt`）。
   - Secrets：
     - `uqp-redis-secret`：仅 1 个键 `uri`（`redis://:<password>@<host>:6379/0`）
     - `uqp-postgres-secret`（键 `password`）、`uqp-console-trino-rg`（键 `url`/`user`/`password`）
     - `uqp-gateway-tls`（键 `server.pem`）、`uqp-console-tls`（键 `tls.crt`/`tls.key`）
     - `uqp-forward-sign-private`（`<forward-kid>.key`，公钥发给 Trino）
     - `uqp-console-sign-private` / `uqp-console-sign-public`（`<console-kid>.key` / `.pem`）
     - `uqp-console-master-key`（`active-version=1`、`v1.key` 为 32B Base64 AES 主密钥 —— **务必异地加密备份**）
     - `uqp-internal-tokens`（键 `workspace`）、`uqp-session-secret`（键 `session-key`）
     - `uqp-kafka-gateway` / `uqp-kafka-meter`（`client.properties` 及证书）
2. **编写 `release.yaml` 并发布**：
   ```bash
   cd uqp-platform/deploy/k8s-production
   helm lint ./chart --strict -n uqp-prod -f release.yaml
   helm template uqp ./chart -n uqp-prod -f release.yaml \
     | kubectl --context "$CTX" -n uqp-prod apply --dry-run=server -f -
   helm upgrade --install uqp ./chart --kube-context "$CTX" -n uqp-prod -f release.yaml --wait
   ```
3. **强制前置闸门（未通过严禁进入 Phase 3）**：
   - `uqp-gateway`、`uqp-console`、`uqp-usage-meter` 全部 Ready 且 0 重启；
   - `uqp-gateway` `/uqp/readyz`、Console `/readyz`、Meter `/livez` 均返回 `200`；
   - 验证 `POST /uqp/v1/authorize` 正常返回 `200`/`403`。

---

### Phase 3：部署 Chart #2 湖仓工作台（`uqp-workspace`）

> **强制顺序**：必须先完成 Phase 2 网关升级并确认 `POST /uqp/v1/authorize` 可用再部署 Workspace（回滚顺序相反）。Workspace 命名空间须打上跨命名空间访问标签：
> `kubectl label ns uqp-workspace uqp.io/console-client=true uqp.io/analytic-client=true`

1. **预建 Workspace 专用 Secrets（命名空间 `uqp-workspace`，严禁使用 Chart #1 同名 Secret）**：
   - `uqp-workspace-db-secret`（键 `url`/`user`/`password`，指向 `uqp_workspace`）
   - `uqp-workspace-redis-secret`（仅 1 个键 `uri`，如 `redis://:<password>@<host>:6379/1`）
   - `uqp-workspace-session-secret`（键 `session-key`，与 Console 独立）
   - `uqp-workspace-console-token`（仅 1 个键 `workspace`，值为 Chart #1 `uqp-internal-tokens` 中的 `workspace` 项）
   - 按需可选：`uqp-workspace-token-crypto`（键 `token-crypto-key`）、`ws-oidc-client`（`client-secret`）、`ws-spark-token`（`token`）、`ws-airflow-auth`（`api-user`/`api-password`）、`ws-jupyter-token`（`token`）、`ws-oa-webhook`（`webhook-secret`）、`ws-ingress-tls`。
2. **编写 `values.workspace.yaml`**（核心参考字段）：
   ```yaml
   namespace: uqp-workspace
   image: registry.corp.internal/uqp/uqp-workspace@sha256:<digest>
   replicas: 2
   tls:
     enabled: false                # 默认内网 HTTP 8080，HTTPS 在 ingress.tls 终结
     caConfigMap: ""               # 若内部调用私签 HTTPS 的 Console/Gateway/SSO，填含 ca.crt 的 ConfigMap
   console:
     url: https://uqp-console.uqp-prod.svc.cluster.local:8443
     publicUrl: https://console.corp.internal/ui/
     proxyEnabled: false
   gateway:
     url: https://uqp-gateway.uqp-prod.svc.cluster.local:8443
     publicUrl: https://gateway.corp.internal
   sso:
     introspectUrl: https://sso.corp.internal/oauth2/introspect
     audience: uqp-gateway
     allowTokenLogin: false
     oidc:
       enabled: true
       # 按企业 IdP 填写 issuerUrl / authorizeUrl / tokenUrl / userinfoUrl / clientId / clientSecretName
   authz:
     url: https://authz.corp.internal
   jupyter:                         # 接入企业多用户 JupyterHub（未填 url 时前端显示「尚未配置真实 Jupyter 服务」）
     mode: "hub"
     url: "http://proxy-public.jupyterhub.svc.cluster.local:8000"
     publicUrl: "https://jupyter.corp.internal"
     tokenSecretName: "ws-jupyter-token"
   security:
     cliQueriesEnabled: true       # 允许 bd-cli 跨端保存/运行个人查询时开启
     csrfEnforceOrigin: true
   governance:
     requireDdlApproval: true
     requireEtlApproval: true
     exportFreeRowLimit: 1000
     enforceSoD: true
     approvalTtlHours: 24
     sandboxSchemas: "sandbox,tmp,temp,dev"
   ingress:
     enabled: true
     className: nginx
     hosts:
       - host: workspace.corp.internal
         paths: [{ path: /, pathType: Prefix }]
     tls:
       - secretName: ws-ingress-tls
         hosts: [workspace.corp.internal]
   ```
3. **校验与发布**：
   ```bash
   cd uqp-platform/deploy/k8s-workspace-production
   helm lint ./chart --strict -n uqp-workspace -f values.workspace.yaml
   helm template uqp-workspace ./chart -n uqp-workspace -f values.workspace.yaml \
     | kubectl --context "$CTX" -n uqp-workspace apply --dry-run=server -f -
   helm upgrade --install uqp-workspace ./chart --kube-context "$CTX" -n uqp-workspace -f values.workspace.yaml --wait
   ```
4. **启动检查**：Workspace 启动自动执行 Flyway `V1`–`V10`，核对 `/readyz`（PG + Redis）返回 `200` 且日志零异常。

---

### Phase 4：首日初始化与上线 10 项验收闸门

1. **Console 首日配置（平台管理员登录 `https://console.corp.internal/ui/`）**：
   - 在「系统运维 → 入口允许网段」录入企业办公网/反代出口 CIDR（反代 CIDR 同步填在 Chart #1 `trustedProxyCidrs.analytic`）。
   - 在「资源池管理 → Trino 引擎」登记 Trino 实例与路由组，并配置同步 **Trino 引擎保护上限**（未配保护上限的 Trino 集群默认拒单）。
   - 在「数据源管理」登记 Trino 数据源（`cid`）、Catalog 清单与企业 `permissionName`。
   - 在「租户管理」创建业务线租户、配额、允许清单、默认资源组、部门绑定与租户管理员。
2. **上线前 10 项必验清单（全部通过方可放量）**：

| # | 验收项 | 通过标准 |
| --- | --- | --- |
| 1 | 工作负载与 Redis 冗余 | 核心 3 Deployment 与 Workspace 均 Ready 零重启；探针 200；自建哨兵 `check.py` 返回 `full_redundancy=true` |
| 2 | 网络与库隔离 | 未打标签命名空间无法访问 Gateway/Console/Workspace；`uqp_workspace_app` 无法读取 `uqp_gateway`/`trino_rg` |
| 3 | OIDC & Token 鉴权 | Console 与 Workspace 分别完成 OIDC 登录、会话独立、缺失/错误 `aud` 被三端一致拒绝 |
| 4 | 真实表权限正反例 | `bd-cli` 与 Workspace 执行真实业务表：有权返回行与 `queryId`，无权/含无权表 JOIN 返回 `403 TABLE_DENIED`，撤权 60s 后生效 |
| 5 | 跨端与资产隔离 | `bd-cli save --workspace` 与网页端闭环；分享链接仅共享定义，无权同事不能借链接查表；作业/运行/脱敏日志按 ACL 隔离 |
| 6 | 生产数据审批闭环 | 沙箱库建表直通；生产库 DDL/Iceberg 返回 `403 DDL_APPROVAL_REQUIRED`；超阈值导出返回 `403 EXPORT_APPROVAL_REQUIRED`；SoD 禁自批；票据一次性核销重放 `409` |
| 7 | Spark Connect（若启用） | Workspace `/ws/api/v1/spark/execute` 验证同源 `TableAuthorizer` 有权/无权表与并发上限 |
| 8 | Airflow 与 JupyterHub（若启用） | Airflow 已发布作业由租户服务主体执行（不依赖个人 Token），未审批草稿无法触发正式运行；存量外部 DAG 发现/绑定遵守单租户排他与 Workspace ACL 且日志脱敏；原生区间补数可创建/暂停/恢复/取消；JupyterHub 两名不同企业账号分别自动建号、启停各自独立容器且内核/文件互不可见 |
| 9 | 切主与计量闭环 | Redis 主从切换后准入与 Meter 计量自动恢复；同一 `queryId` 对齐 Trino 终态、Kafka 事件与 Redis 1d/7d 用量 |
| 10 | 监控、备份与回滚闸门 | Prometheus 抓取与告警规则加载正常；已异地加密备份 PG、`uqp-console-master-key` 全版本、`release.yaml` 与镜像 `@sha256` 清单 |

---

## 4. 接手 Agent 关键文件速查索引

- **总览与架构**：[README.md](../README.md) · [平台设计](design.md) · [生产部署](deploy.md) · [使用指南](user-guide.md)
- **企业接入契约**：[企业接入边界](contracts/README.md) · [OpenAPI 3.0.3 契约](contracts/enterprise-identity-and-grants.openapi.yaml)
- **Chart #1（分析核心）**：[values.yaml](../uqp-platform/deploy/k8s-production/chart/values.yaml) · [redis-sentinel.example.yaml](../uqp-platform/deploy/k8s-production/redis-sentinel.example.yaml)
- **Chart #2（湖仓工作台）**：[values.yaml](../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) · [Airflow 托管说明](../uqp-platform/deploy/k8s-workspace-production/chart/README.md)
- **可选组件**：[Redis Sentinel Chart](../uqp-platform/deploy/examples/redis-sentinel/values-production.yaml) · [Airflow 3 回调适配器](../integrations/airflow/README.md) · [历史用量归档](../uqp-platform/deploy/usage-archive)
- **AI 智能体查数技能**：[.agents/skills/uqp-query/SKILL.md](../.agents/skills/uqp-query/SKILL.md)

---

## 5. 接手 Agent 第一时间待办（直接可执行）

1. 向企业身份/权限团队核实并填写 `UQP_SSO_INTROSPECT_URL`、`UQP_SSO_AUDIENCE`、`UQP_HR_URL`、`UQP_AUTHZ_URL` 及 Console / Workspace 各自的 OIDC Client 凭据。
2. 在企业镜像仓完成 Phase 0 构建，记录 4 个镜像的 `@sha256` 摘要并填入 `release.yaml` 与 `values.workspace.yaml`。
3. 协同 DBA 完成 Phase 1 双向库隔离建库与 Redis 哨兵单密码初始化，备份 `uqp-console-master-key`。
4. 严格按 **Phase 2（Chart #1）→ 验证 `/uqp/v1/authorize` → Phase 3（Chart #2）→ Phase 4（10 项上线验收）** 推进并回传验收记录。
