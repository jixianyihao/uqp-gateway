# 企业接入边界

用户沿用企业身份认证和角色。申请、审批、执行和审计由 UQP 在平台内完成，见[平台内置审批](#built-in-approvals)。下表列出各功能的对接边界，企业真实环境尚未联调。

| 交接对象 | 企业侧提供 | 核对入口 |
| --- | --- | --- |
| 身份、组织与权限中心 | 令牌内省、部门路径、数据角色、表授权 | [四项 HTTP 契约](enterprise-identity-and-grants.openapi.yaml) |
| 统一登录团队 | 浏览器授权码流程、客户端注册与回调地址 | [浏览器登录](#browser-login) |
| Git 平台团队 | 审核适配器、受保护分支与目录审核规则 | [Java 接口与发布配置](../deploy.md#git-airflow3) |
| 调度与计算团队 | Airflow 执行 DAG、服务身份、原生 Kubernetes Spark 执行环境 | [部署模式](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md) · [执行与回执](../../integrations/airflow/README.md) |
| 数据产物管理团队 | 局部重跑所需的不可变输入及产物证明 | [RepairEvidence 接口](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/RepairEvidence.java) |

## 交给企业适配团队的接口

[下载 OpenAPI 3.0.3](enterprise-identity-and-grants.openapi.yaml)。四个接口均由 UQP 主动调用。契约中的地址为占位符，客户端不负责供应方的内部审批、人员同步或密钥发放。

| 企业提供 | 调用方与配置 | 输入与用途 |
| --- | --- | --- |
| 令牌内省 | 网关、Console、Workspace 配置 `UQP_SSO_INTROSPECT_URL` 和 `UQP_SSO_AUDIENCE` | 向完整地址发送表单字段 `token`。企业返回稳定主账号 `sub` 和受众 `aud`。无效或到期令牌返回 `active=false`。 |
| 部门路径 | 网关和 Console 配置 `UQP_HR_URL` | `GET /employees/{account}`。返回从根到叶的部门标识。部门归属与租户成员、资源规则分别匹配。 |
| 数据角色 | 权限中心基址 `UQP_AUTHZ_URL` | `GET /accounts/{account}/data-roles`。以登录主账号查询，按原字符串匹配角色。 |
| 表授权 | 同一权限中心 | `POST /table-grants`。按 `permissionName`、`schema`、`table` 分别返回读角色和写角色。写权不隐含读权。 |

生产网关的属性分别为 `uqp.auth.sso.introspection-url`、`uqp.auth.sso.audience`、`uqp.identity.hr.url`、`uqp.authz.url`。Workspace 使用独立部署配置，启用 Spark Connect 时要设置 `authz.url`，同一张湖仓表和 Trino 侧使用同一个全局权限名。账号与权限名须在该权限域内唯一，接口没有按租户消歧的字段。租户准入由调用方先行处理。

三端请同时配置同一个受众，默认 `uqp-gateway`。升级前用测试账号确认内省响应包含匹配字符串或字符串数组。配置了受众的 Workspace 也会拒绝缺少 `aud` 的响应。浏览器 OIDC 授权码与 PKCE 由各应用的 `UQP_OIDC_*` 配置控制。直接令牌登录受 `UQP_ALLOW_TOKEN_LOGIN` 控制，工作台和控制台分别签发会话。

若企业已有相同协议，配置地址即可复用默认 HTTP 客户端。若需改字段、增加签名或使用自有 SDK，可在受信接入层转换。网关的 `TokenAuthenticator` 和 `AccessAuthorizer` 已绑定默认实现。单独替换网关实现不会替换 Console 或 Workspace 的客户端。

<a id="browser-login"></a>

### 浏览器登录

Console 与 Workspace 分别注册 OIDC 回调。下表为默认路径，按各自对外 HTTPS 地址拼接。显式设置 `UQP_OIDC_REDIRECT_URI` 时，以对应应用的完整配置值为准。企业身份提供方需支持授权码和 PKCE S256。

| 应用 | 浏览器入口 | 身份提供方回调 |
| --- | --- | --- |
| Console | `GET /api/v1/auth/oidc/login` | `GET /api/v1/auth/oidc/callback` |
| Workspace | `GET /ws/api/v1/auth/oidc/login` | `GET /ws/api/v1/auth/oidc/callback` |

联调时分别从两个入口完成登录，核对稳定主账号、所属租户与会话注销。令牌内省由服务端调用，`UQP_SSO_INTROSPECT_URL` 应指向内省服务的完整地址。

## 操作权限与数据权限

| 场景 | 如何判定 |
| --- | --- |
| 查询、问数、资产复用 | 先检查个人身份、租户和可见性。查询每张物理源表都需要本人读权，写入另验目标表写权。资产可见、租户管理员和资源队列资格均不单独授予表权。 |
| `bd-cli` 与智能体 | 使用本人凭据。SQL 走分析网关，跨端查询保存经 Workspace 解析同一身份并重新校验表权限。 |
| 开发、试跑与提交 | 按提交人核对每个节点的表级读写。没有表权限时不得把新版本交付调度器。这里只定义表级授权，不包含行、列授权或脱敏服务。 |
| 已生效的企业 ETL | 归租户，使用冻结版本和租户服务主体。定时、重试、补数和局部重跑不查询发布人的个人表权限。人工触发仍需作业运行权。查看运行、日志及质量计数遵循各自权限。 |

Trino 分析网关与 Spark Connect 共用 [TableAuthorizer](../../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)。角色与表授权默认缓存 60 秒，缺项拒绝，缓存未命中且上游不可用时拒绝放行。发布后执行边界见 [JobRunPolicy](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/JobRunPolicy.java)。

<a id="built-in-approvals"></a>

## 平台内置审批

申请人和审批人用企业账号登录，平台根据账号和当前租户判定审批权限。审批流程无需外部审批服务。

**角色范围**　外部数据角色用于校验表级读写。管理权限沿用 [Console 的角色映射](../../uqp-platform/uqp-console/src/main/java/io/uqp/console/auth/ConsoleUsers.java)，平台管理员来自 `UQP_CONSOLE_ADMINS`，租户管理员来自 `uqp_tenant_admin`。Workspace 复用 Console 返回的管理范围。拥有表写权不会自动获得审批权。

| 场景 | 申请与审批入口 | 批准后 |
| --- | --- | --- |
| Workspace 的表变更、入湖、导出和常规 ETL 发布 | 用户从业务页面提交。本租户管理员或平台管理员在当前租户的「审批与主体 → 待处理申请」处理。默认禁止自批 | 申请人在「我的申请」执行、发布或凭票下载。票据默认有效 24 小时，只能核销一次 |
| Console 的租户配额、临时提额、资源隔离和扩容 | 租户管理员在「我的资源」提交，平台管理员在「审批与变更」处理 | 平台可直接应用的变更随批准生效。需要运维交付的申请进入 `DELIVERY_PENDING`，完成后由平台管理员确认交付 |

**Workspace**　使用 `POST /ws/api/v1/approvals` 提交，`GET /ws/api/v1/approvals?scope=pending` 读取待办。以 `/ws/api/v1/approvals/{id}` 为前缀，分别 POST 到 `/approve`、`/reject`、`/withdraw` 或 `/execute`。审批意见字段为 `comment`。导出在下载时核销，常规 ETL 发布绑定已审批版本，调度执行沿用租户服务主体。

**Console**　使用 `POST /api/v1/approvals` 提交，`GET /api/v1/approvals?status=PENDING` 读取待办。以 `/api/v1/approvals/{id}` 为前缀，分别 POST 到 `/approve`、`/reject`、`/cancel` 或 `/deliver`。审批意见字段为 `note`，操作回执中的 `requestStatus` 表示工单状态。

两端分别记录审批和操作审计。若现场需对接企业 OA，可选配置 `governance.oaWebhookUrl` / `oaWebhookSecretName`，由 OA 携带 `X-Uqp-Signature: sha256=<hex>` 回调 `POST /ws/api/v1/approvals/oa-callback`。启用企业 Git 发布后，ETL 发布按仓库审核规则处理，其他审批仍在平台内完成。

## 调度侧交接

共享托管 `airflow.hostedDags` 与企业 Git 发布 `gitRelease.enabled` 互斥，生产 Chart 默认均关闭。Git 模式下，联调时应核实 Airflow 返回非空 `bundle_version`，并确认提交、运行回执和修复预览对应同一版本。配置与凭据分工见 [Workspace 生产部署](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md)。

Workspace 交互式 Spark 通过 `POST /ws/api/v1/spark/execute` 直连 Spark Connect。企业 Git 作业由 `runnerDagId` 指向的现场执行 DAG 承接，原生 Kubernetes Spark 由现场执行器实现。本地托管示例（`k8s-local/airflow3`）仅执行 Trino 任务。MySQL 由 Trino 原生 Catalog 访问。

- [Git 审核适配器](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitReviewAdapter.java) 由企业实现。按仓库和目录匹配审核人，合并后核验 DAG 与发布版本。
- [Airflow 回调说明](../../integrations/airflow/README.md) 覆盖周期运行登记、质量回执与修复节点决策。企业绑定自己的执行器和组织内凭据，平台只信任独立的服务身份。
- [RepairEvidence 接口](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/RepairEvidence.java) 由企业核实不可变输入与产物。无证明时禁止依赖这些产物的局部重跑。独立失败分支可单独处理。

## 联调验收

1. 用相同个人凭据在三个入口核对账号、租户和数据角色。用无效、缺失受众以及错误受众的响应验证拒绝登录。
2. 为测试账号只授权一张源表，验证单表可读、含另一张未授权表的 JOIN 被拒绝、写入无权目标表被拒绝。授予租户管理角色后重复测试，结论应相同。
3. 使用同一湖仓权限名分别执行 Trino 和 Spark 受控查询。撤权后等待授权缓存到期，再验证个人查询和新版本提交被拒绝。已发布的租户任务应仍能执行。
4. 禁用原服务主体，确认无法继续创建新的调度投递。使用无日志权的成员查看同一次运行，只展示允许的结果摘要。
5. 用真实峰值分布开展容量验证。三千注册用户只用于估算人员和资产规模，不等同于并发查询数。
