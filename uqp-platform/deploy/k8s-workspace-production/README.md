<a id="uqp-湖仓工作台uqp-workspace独立生产部署-helm-chart"></a>

# UQP 湖仓工作台生产部署

Workspace 面向业务人员、分析师和工程师，支持保存查询、分析数据、开发作业和查看运行记录。此 Chart 仅部署 `uqp-workspace`。先部署[分析核心](../k8s-production/README.md#helm-发布)，再接入企业已有的身份服务、调度和计算资源。

**表授权升级顺序**　先在所有共享、专用网关验证 `POST /uqp/v1/authorize`，再升级 Workspace。Spark 业务表访问需要 `authz.url`，`sparkConnect.catalogPermissions` 必须与网关登记的权限标识一致。详见[配置、验收及回退](../../../docs/table-authorization.md)。

**Airflow 交接**　启用 `airflow.url` 时，先确认企业 DAG 能按既有执行配置独立运行。Workspace 在提交前检查表读写权限，提交后仅跟踪运行和按授权读取日志。新版不再向企业 DAG 发送 `bearerToken`、`sessionCookie` 和 `workspaceUrl`。依赖这些字段的旧 DAG 需先适配。生产不要设置本地演示专用的 `UQP_AIRFLOW_DEMO_CALLBACK_URL`。当前手动提交的 `conf.tasks` 仍含 SQL，限制调度后台及元数据库访问。详见[调度交接约定](../../../docs/architecture/airflow-integration.md)。

需要让智能体创建的个人查询在工作台可见时，将 `security.cliQueriesEnabled` 设为 `true`。默认关闭，和网页手工 Token 登录相互独立。上线前核对 [CLI 资产接口、V3 迁移、验证和回退](../../../docs/workspace-cli.md)。

两套 Chart 分别管理应用版本和数据库凭据。部门可以共用同一套 Workspace、Trino 集群和企业 Airflow，按租户、项目和作业授权。Spark Connect 用于工作台直连开发，企业 Airflow 使用已有的 Kubernetes Spark 弹性算力。新增租户不要求复制服务或集群。

## 1. 两套 Helm Chart 边界与数据库隔离

| 维度 | 分析核心 [uqp](../k8s-production/chart) | 工作台 [uqp-workspace](chart) |
|---|---|---|
| 覆盖组件 | `uqp-gateway`、`uqp-console`、`uqp-usage-meter` | `uqp-workspace` |
| 命名空间示例 | `uqp-core` | `uqp-workspace` |
| 数据库 | **`uqp_gateway`**（账号 `uqp_admin`）+ **`trino_rg`** | **`uqp_workspace`**（独立账号 `uqp_workspace_app`，支持独立物理 PostgreSQL 实例） |
| 凭据边界 | 核心服务读取自己的数据库凭据和签名密钥 | 使用工作台专用 Secret。Chart 会拒绝部分已知的核心 Secret 名称，运维人员还需核查实际凭据和数据库授权。 |
| 缓存隔离 | `uqp-redis-secret` | 独立 `uqp-workspace-redis-secret`（支持独立 Redis / Sentinel） |
| 通信 | Console 提供工作台身份和配额接口，分析网关提供 Trino 查询与授权接口 | `console.url` 和 `gateway.url` 指向集群可访问的 HTTPS 地址。默认 `console.proxyEnabled: false`，管理员通过 `console.publicUrl` 访问独立控制台。 |

## 2. 独立 PostgreSQL 数据库初始化（严格库隔离）

工作台使用独立的数据库和应用账号，可以复用已有 PostgreSQL 实例。以下为新建环境示例。先按实际资源替换库名和角色名，并检查其他业务角色是否依赖 `PUBLIC` 的默认连接权。已运行的共享库需要先保留合法服务账号的访问，再按现场变更流程调整默认授权。安装后应以各应用身份验证本库允许、跨库拒绝。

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

以下命令在本目录执行。示例假定核心位于 `uqp-core`，工作台位于新命名空间 `uqp-workspace`。确认 `CTX` 指向目标集群。两种客户端标签允许该命名空间访问 Console 与分析网关，仅给受控的工作台命名空间授权。另行核对 DNS、出站规则及证书域名。

```bash
: "${CTX:?目标集群 context}"
kubectl --context "$CTX" create namespace uqp-workspace
kubectl --context "$CTX" label namespace uqp-workspace uqp.io/console-client=true uqp.io/analytic-client=true
```

按 [values.yaml](chart/values.yaml) 和[工作台 Deployment](chart/templates/deployment.yaml) 预建工作台专用凭据。数据库 Secret 使用 `url`、`user`、`password`，Redis 使用 `uri`，会话使用 `session-key`，TLS 使用 `tls.crt` 和 `tls.key`，CA ConfigMap 使用 `ca.crt`。`console.tokenSecretName` 的 `workspace` 键须与 Console 内部凭据的同名值匹配。只分发这一项。使用 Sentinel、OIDC、Spark Connect 或 Airflow 时，另核对各自的凭据字段。

将以下配置保存为 `values.workspace.yaml`。替换镜像摘要和地址，核对各 Secret 的名称与命名空间。此示例仅连接分析核心与身份服务，额外的计算和调度接口按需配置。

```yaml
image: registry.example.org/uqp/uqp-workspace@sha256:<digest>
console:
  url: https://uqp-console.uqp-core.svc.cluster.local:8443
  publicUrl: https://console.example.org
gateway:
  url: https://uqp-gateway.uqp-core.svc.cluster.local:8443
sso:
  introspectUrl: https://sso.example.org/introspect
```

用同一份配置验证模板并安装。默认服务类型为 `ClusterIP`，对外访问还需配置入口及来源命名空间，默认客户端标签为 `uqp.io/workspace-client=true`。

```bash
helm lint ./chart --strict -n uqp-workspace -f values.workspace.yaml
helm template uqp-workspace ./chart -n uqp-workspace -f values.workspace.yaml |
  kubectl --context "$CTX" -n uqp-workspace apply --dry-run=server -f -
helm upgrade --install uqp-workspace ./chart --kube-context "$CTX" \
  --namespace uqp-workspace \
  -f values.workspace.yaml --wait
```

部署后用测试账号登录，验证一张已授权表和一张未授权表。启用多端保存时，验证同一账号、同一租户的工作台可打开 CLI 保存的查询。接入调度后按[作业授权手册](../../../docs/workspace-job-access.md)检查运行可见性与独立日志权限。使用本地演示 DAG 无法替代企业环境验收。

## 4. 本地校验

在本目录使用已安装 Helm 与 PyYAML 的 Python 环境。若缺少 Helm，测试会跳过。

```bash
python3 -m unittest test_helm_chart.py -v
```
