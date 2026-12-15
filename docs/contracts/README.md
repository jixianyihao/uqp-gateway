# 企业接入边界

企业提供身份、组织与数据授权事实。UQP 负责使用这些事实作出准入决定，检查租户、角色、资产、作业和数据权限，记录审计。这里不保存企业人员主数据，不新增授权库。本文所述契约已在仓库定义，尚未用企业真实地址和凭据验收。

| 交接对象 | 企业侧提供 | 核对入口 |
| --- | --- | --- |
| 身份、组织与权限中心 | 令牌内省、部门路径、数据角色、表授权 | [四项 HTTP 契约](enterprise-identity-and-grants.openapi.yaml) |
| 统一登录团队 | 浏览器授权码流程、客户端注册与回调地址 | [浏览器登录](#browser-login) |
| 企业审批系统团队 | 接收审批摘要，按审批单回传决定 | [审批通知、回调与签名](#enterprise-approvals) |
| Git 平台团队 | 审核适配器、受保护分支与目录审核规则 | [Java 接口与发布配置](../deploy.md#git-airflow3) |
| 调度与计算团队 | Airflow 执行 DAG、服务身份、原生 Kubernetes Spark 执行环境 | [部署模式](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md) · [执行与回执](../../integrations/airflow/README.md) |
| 数据产物管理团队 | 局部重跑所需的不可变输入及产物证明 | [RepairEvidence 接口](../architecture/workspace-repair-evidence.md) |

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
| bd-cli 与 AresClaw | bd-cli 使用本人凭据。SQL 走分析网关，跨端查询保存经 Workspace 解析同一身份。AresClaw 按绑定账号和所选专家问数，保存或送审沿用平台接口。 |
| 开发、试跑与提交 | 按提交人核对每个节点的表级读写。没有表权限时不得把新版本交付调度器。这里只定义表级授权，不包含行、列授权或脱敏服务。 |
| 已生效的企业 ETL | 归租户，使用冻结版本和租户服务主体。定时、重试、补数和局部重跑不查询发布人的个人表权限。人工触发仍需作业运行权。查看运行、日志及质量计数遵循各自权限。 |

Trino 分析网关与 Spark Connect 共用 [TableAuthorizer](../../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)。角色与表授权默认缓存 60 秒，缺项拒绝，缓存未命中且上游不可用时拒绝放行。发布后执行边界见 [JobRunPolicy](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/JobRunPolicy.java)。

<a id="enterprise-approvals"></a>

## 企业审批系统

在 Workspace Chart 中，`governance.oaWebhookUrl` 指向企业接收通知的完整地址，`governance.oaWebhookSecretName` 引用含 `webhook-secret` 的 Secret。对应环境变量为 `UQP_GOVERNANCE_OA_WEBHOOK_URL` 和 `UQP_GOVERNANCE_OA_WEBHOOK_SECRET`。只配置地址时，出站通知不带签名，入站回调不可用。联调双向签名时应同时配置两项。

**发送审批申请**　创建本地审批单后，Workspace 异步向企业审批系统 POST 一份 JSON 摘要，字段为 `approvalId`、`tenant`、`kind`、`title`、`riskLevel`、`requesterAccount`、`targetSummary`、`payloadSha256`。请求超时设为 5 秒。当前发送端不根据响应重试，创建审批单成功不能证明对方已收件。双方可用 `approvalId` 对账。

**回传审批结果**　企业审批系统调用 Workspace 的 `POST /ws/api/v1/approvals/oa-callback`，使用 `Content-Type: application/json`。必填 `approvalId` 和 `decision`，决定取 `APPROVE` 或 `REJECT`。建议同时发送稳定的外部审批单号、审核人主账号与审批意见，方便重试和审计。示例中的审批 ID 应替换为通知中的原值。

```json
{"approvalId":"apr-0123456789ab","externalOaId":"APP-2026-001","decision":"APPROVE","approverAccount":"reviewer01","comment":"同意"}
```

**签名**　双方分别对各自发送的 UTF-8 JSON 原文计算 HMAC-SHA256，密钥按 UTF-8 编码。请求头 `X-Uqp-Signature` 的值为 `sha256=` 加 64 位小写十六进制摘要。签名后保持空格、字段顺序和换行不变。`payloadSha256` 标识审批载荷，不能用作消息签名。

| 回调结果 | 调用方处理 |
| --- | --- |
| 200 | 读取审批单 `status`，批准为 `APPROVED`，驳回为 `REJECTED`。后续执行仍须经过执行入口。当前状态仍与原决定一致且 `externalOaId` 相同时，重复回调返回原记录。 |
| 400 / 401 | 分别核查 JSON 与必填字段、签名头与原文。 |
| 404 / 409 | 核对审批单 ID、当前状态、原决定和外部审批单号。作业已删除或送审快照不一致时也会阻止批准。先对账，避免反复提交。 |
| 503 | 核对 Workspace 是否已加载回调密钥。 |

联调至少覆盖错误签名、批准、驳回和重复回调。处理逻辑见 [ApprovalService](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/ApprovalService.java) 与 [ApprovalStore](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/ApprovalStore.java)，回调样例见 [审批集成测试](../../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/GovernanceAndApprovalsTest.java)。

## 调度侧交接

共享托管 `airflow.hostedDags` 与企业 Git 发布 `gitRelease.enabled` 互斥，生产 Chart 默认均关闭。Git 模式下，联调时应核实 Airflow 返回非空 `bundle_version`，并确认提交、运行回执和修复预览对应同一版本。配置与凭据分工见 [Workspace 生产部署](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md)。

Workspace 交互式 Spark 通过 `POST /ws/api/v1/spark/execute` 直连 Spark Connect。企业 Git 作业由 `runnerDagId` 指向的现场执行 DAG 承接，原生 Kubernetes Spark 由现场执行器实现。[本地托管示例](../architecture/airflow-hosting.md) 仅执行 Trino 任务。MySQL 由 Trino 原生 Catalog 访问。

- [Git 审核适配器](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitReviewAdapter.java) 由企业实现。按仓库和目录匹配审核人，合并后核验 DAG 与发布版本。
- [Airflow 回调说明](../../integrations/airflow/README.md) 覆盖周期运行登记、质量回执与修复节点决策。企业绑定自己的执行器和组织内凭据，平台只信任独立的服务身份。
- [复用证明接口](../architecture/workspace-repair-evidence.md) 由企业核实不可变输入与产物。无证明时禁止依赖这些产物的局部重跑。独立失败分支可单独处理。

## 联调验收

1. 用相同个人凭据在三个入口核对账号、租户和数据角色。用无效、缺失受众以及错误受众的响应验证拒绝登录。
2. 为测试账号只授权一张源表，验证单表可读、含另一张未授权表的 JOIN 被拒绝、写入无权目标表被拒绝。授予租户管理角色后重复测试，结论应相同。
3. 使用同一湖仓权限名分别执行 Trino 和 Spark 受控查询。撤权后等待授权缓存到期，再验证个人查询和新版本提交被拒绝。已发布的租户任务应仍能执行。
4. 禁用原服务主体，确认无法继续创建新的调度投递。使用无日志权的成员查看同一次运行，只展示允许的结果摘要。
5. 用真实峰值分布开展容量验证。三千注册用户只用于估算人员和资产规模，不等同于并发查询数。
