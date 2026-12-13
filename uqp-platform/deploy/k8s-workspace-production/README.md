# UQP 湖仓工作台（`uqp-workspace`）独立生产部署 Helm Chart

**表授权升级顺序**　先在所有共享、专用网关验证 `POST /uqp/v1/authorize`，再升级 Workspace。Spark 业务表访问需要 `authz.url`，`sparkConnect.catalogPermissions` 必须与网关登记的权限标识一致。详见[配置、验收及回退](../../../docs/table-authorization.md)。

**Airflow 交接**　启用 `airflow.url` 时，先确认企业 DAG 能按既有执行配置独立运行。Workspace 在提交前检查表读写权限，提交后仅跟踪运行和按授权读取日志。新版不再向企业 DAG 发送 `bearerToken`、`sessionCookie` 和 `workspaceUrl`。依赖这些字段的旧 DAG 需先适配。生产不要设置本地演示专用的 `UQP_AIRFLOW_DEMO_CALLBACK_URL`。当前手动提交的 `conf.tasks` 仍含 SQL，限制调度后台及元数据库访问。详见[调度交接约定](../../../docs/architecture/airflow-integration.md)。

需要让智能体创建的个人查询在工作台可见时，将 `security.cliQueriesEnabled` 设为 `true`。默认关闭，和网页手工 Token 登录相互独立。上线前核对 [CLI 资产接口、V3 迁移、验证和回退](../../../docs/workspace-cli.md)。

本目录是 **UQP 湖仓工作台面** 的完全独立生产 Helm Chart（`name: uqp-workspace`），与 UQP 核心控制面/数据运行面 Chart（[`deploy/k8s-production/chart`](../k8s-production/chart)）**彻底解耦、两套独立发版、严格数据库库隔离**。

## 1. 两套 Helm Chart 边界与数据库隔离

| 维度 | Chart #1：`deploy/k8s-production/chart`（`uqp`） | Chart #2：`deploy/k8s-workspace-production/chart`（`uqp-workspace`） |
|---|---|---|
| 覆盖组件 | `uqp-gateway`、`uqp-gateway-serving`、`uqp-console`、Adapters、Parser、Meter | `uqp-workspace`（25 大湖仓工作台模块） |
| 独立命名空间 / 集群 | 例：`uqp-core`（独立域名 `console.corp.local` / `gateway.corp.local`） | 例：`uqp-workspace`（独立域名 `workspace.corp.local`） |
| 数据库 | **`uqp_gateway`**（账号 `uqp_admin`）+ **`trino_rg`** | **`uqp_workspace`**（独立账号 `uqp_workspace_app`，支持独立物理 PostgreSQL 实例） |
| 密钥隔离 | 持有 `uqp-postgres-secret`、`uqp-console-master-key`、`uqp-console-sign-private` | **Helm Schema 与模板双层硬拦截**，严禁挂载任何控制面/网关 Secret |
| 缓存隔离 | `uqp-redis-secret` | 独立 `uqp-workspace-redis-secret`（支持独立 Redis / Sentinel） |
| 跨面通信 | 仅开放 `/internal/v1/workspace/**` 与分析网关 `8443` | 默认 `console.proxyEnabled: false`（纯工作台零反代），管理员通过 `console.publicUrl` 跳独立控制台 |

## 2. 独立 PostgreSQL 数据库初始化（严格库隔离）

推荐为 `uqp-workspace` 分配**独立物理 PostgreSQL 15+ 实例**；如共用 PG 集群，必须执行以下双向库隔离 SQL：

```sql
CREATE ROLE uqp_workspace_app LOGIN PASSWORD '<STRONG_WORKSPACE_DB_PASSWORD>';
CREATE DATABASE uqp_workspace OWNER uqp_workspace_app ENCODING 'UTF8';

-- 双向库隔离：严禁工作台访问控制面/网关库，严禁控制面访问工作台库
REVOKE ALL ON DATABASE uqp_gateway FROM PUBLIC, uqp_workspace_app;
REVOKE ALL ON DATABASE trino_rg FROM PUBLIC, uqp_workspace_app;
REVOKE ALL ON DATABASE uqp_workspace FROM PUBLIC, uqp_admin;
GRANT ALL PRIVILEGES ON DATABASE uqp_workspace TO uqp_workspace_app;

\c uqp_workspace
ALTER SCHEMA public OWNER TO uqp_workspace_app;
REVOKE ALL ON SCHEMA public FROM PUBLIC, uqp_admin;
GRANT ALL ON SCHEMA public TO uqp_workspace_app;
```

## 3. 独立部署示例

若两套 Chart 部署在同一 K8s 集群的不同命名空间（`uqp-core` 与 `uqp-workspace`），给工作台命名空间打上客户端标签即可通过核心 Chart 的 NetworkPolicy 访问控制面与分析网关：

```bash
kubectl create namespace uqp-workspace
kubectl label namespace uqp-workspace uqp.io/console-client=true uqp.io/analytic-client=true
```

准备独立 Secret 后，使用独立 `values.workspace.yaml` 安装：

```bash
helm upgrade --install uqp-workspace ./chart \
  --namespace uqp-workspace \
  -f values.workspace.yaml
```

## 4. 本地校验

```bash
python3 -m unittest test_helm_chart.py -v
```
