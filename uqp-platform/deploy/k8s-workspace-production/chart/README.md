# Workspace 生产部署中的 Airflow 3.4.1

此 Chart 部署 Workspace。企业需独立部署 Airflow、DAG 和执行器。默认两个发布开关均关闭，配置 `airflow.url` 只接通共享 Airflow API，不会自动生成周期 DAG。

| 发布方式 | 显式配置 | 企业侧交付 |
| --- | --- | --- |
| 共享托管 | `airflow.hostedDags=true` | 发布快照同步器、手工作业 DAG、按发布版本生成的周期 DAG 和执行器 |
| 企业 Git | `gitRelease.enabled=true` | 企业 Git 审核适配器、Airflow DAG Bundle、执行器和所需回执接口 |

两种发布方式互斥。Git 模式的独立 Secret 提供 `config-json` 和 `airflow-token`。开启 `gitRelease.runnerCallbacks` 时，同一个 Secret 还要提供 `runner-credentials`。共享 API 仍可独立用于查询调度器状态。

## 启用共享托管

在已有的生产 values 中加入以下配置，替换为实际服务地址和同命名空间的 Secret 名称。

```yaml
airflow:
  url: https://airflow.uqp-etl.svc:8080
  authSecretName: ws-airflow-auth
  defaultDagId: uqp_workspace_runner
  hostedDags: true
  runnerSecretName: ws-hosted-runner
gitRelease:
  enabled: false
```

* `url` 填 API 服务根地址，保留反向代理前缀，省略 `/api/v2`。需要独立浏览器入口时设置 `publicUrl`。生产连接应使用 HTTPS，按现场证书链设置可信 CA。
* `authSecretName` 提供 `api-user` 和 `api-password`，用于 Workspace 调用 Airflow API。开启托管后，`runnerSecretName` 必须指向另一份专用 Secret。
* 专用 Secret 的 `runner-credentials` 键保存非空 JSON 数组。每项仅含 `tenant`、`servicePrincipalClientId`、`tokenSha256`。每个租户和执行主体组合对应一个唯一令牌，摘要为令牌本身的 SHA-256 小写十六进制。令牌由 32 到 256 位字母、数字、下划线或短横线组成。原始令牌仅存于企业执行器侧。轮换后滚动更新 Workspace。
* 通过 `networkPolicy.clientNamespaceLabels` 允许同步器访问 Workspace。使用非默认出站端口时，按需设置 `networkPolicy.egressRules`。Chart 不会自动扩大网络访问范围。

## 企业执行器接口

1. 同步器使用 HTTPS 调用 `POST /ws/api/v1/internal/etl/hosted/releases`，以 `Authorization: Bearer <令牌>` 认证。注意本 Chart 默认 `tls.enabled=false`（集群内 Pod 监听 HTTP `8080`、由对外 Ingress 终结 TLS），因此同步器应指向 Workspace 的 HTTPS Ingress 地址；若同步器需在集群内直连 Service，请开启 `tls.enabled=true`（自动切换 Service/Ingress 端口为 `8443`）。JSON 请求体仅包含 `tenant` 和 `servicePrincipalClientId`。返回的 `releases` 数组含当前已审批的任务快照和调度参数，涉及真实 SQL，须限制读权限并禁止将响应写入日志。
2. 执行器按租户、作业、审批 ID 和载荷摘要绑定版本。手工触发使用 `defaultDagId`，核对运行 ID、服务主体和审批信息，从已校验快照读取任务。缺少匹配版本、快照过期或主体失效时停止执行。发布后使用租户服务主体，无需重新校验开发者个人表权限。
3. 仅对 `enabled=true` 且 `scheduleCron` 非空的发布生成周期 DAG，按发布时区、任务依赖、重试及超时运行。DAG ID 为 `uqp_` 加 `tenant/jobId/approvalId/payloadSha256` 字符串的 SHA-256 小写十六进制前 32 位。版本失效或计划停用后停止旧 DAG 的后续执行。
4. Airflow 自己触发周期运行，Workspace 只通过 Airflow API 核对运行记录。验收时检查运行类型为 `scheduled`、触发者为 `timetable`、运行 ID 以 `scheduled__` 开头且 `conf` 为空，再核对 Workspace 中的时间、状态和授权日志。不要通过人工运行入口伪造周期记录。

Helm 仅校验配置和凭据引用。上线前还需核对 Secret 真实内容、执行器支持的引擎和任务类型、DAG 载入情况与网络连通性。
