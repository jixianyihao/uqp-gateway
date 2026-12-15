# 企业接入边界

企业提供身份、组织与数据授权事实。UQP 负责使用这些事实作出准入决定，检查租户、角色、资产、作业和数据权限，记录审计。这里不保存企业人员主数据，不新增授权库。本文所述契约已在仓库定义，尚未用企业真实地址和凭据验收。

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

## 操作权限与数据权限

| 场景 | 如何判定 |
| --- | --- |
| 查询、问数、资产复用 | 先检查个人身份、租户和可见性。查询每张物理源表都需要本人读权，写入另验目标表写权。资产可见、租户管理员和资源队列资格均不单独授予表权。 |
| bd-cli 与 AresClaw | bd-cli 使用本人凭据。SQL 走分析网关，跨端查询保存经 Workspace 解析同一身份。AresClaw 按绑定账号和所选专家问数，保存或送审沿用平台接口。 |
| 开发、试跑与提交 | 按提交人核对每个节点的表级读写。没有表权限时不得把新版本交付调度器。这里只定义表级授权，不包含行、列授权或脱敏服务。 |
| 已生效的企业 ETL | 归租户，使用冻结版本和租户服务主体。定时、重试、补数和局部重跑不查询发布人的个人表权限。人工触发仍需作业运行权。查看运行、日志及质量计数遵循各自权限。 |

Trino 分析网关与 Spark Connect 共用 [TableAuthorizer](../../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)。角色与表授权默认缓存 60 秒，缺项拒绝，缓存未命中且上游不可用时拒绝放行。发布后执行边界见 [JobRunPolicy](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/JobRunPolicy.java)。

## 调度侧交接

- [Git 审核适配器](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/GitReviewAdapter.java) 由企业实现。按仓库和目录匹配审核人，合并后核验 DAG 与发布版本。
- [Airflow 回调说明](../../integrations/airflow/README.md) 覆盖周期运行登记、质量回执与修复节点决策。企业绑定自己的执行器和组织内凭据，平台只信任独立的服务身份。
- [复用证明接口](../architecture/workspace-repair-evidence.md) 由企业核实不可变输入与产物。无证明时禁止依赖这些产物的局部重跑。独立失败分支可单独处理。

## 联调验收

1. 用相同个人凭据在三个入口核对账号、租户和数据角色。用无效、缺失受众以及错误受众的响应验证拒绝登录。
2. 为测试账号只授权一张源表，验证单表可读、含另一张未授权表的 JOIN 被拒绝、写入无权目标表被拒绝。授予租户管理角色后重复测试，结论应相同。
3. 使用同一湖仓权限名分别执行 Trino 和 Spark 受控查询。撤权后等待授权缓存到期，再验证个人查询和新版本提交被拒绝。已发布的租户任务应仍能执行。
4. 禁用原服务主体，确认无法继续创建新的调度投递。使用无日志权的成员查看同一次运行，只展示允许的结果摘要。
5. 用真实峰值分布开展容量验证。三千注册用户只用于估算人员和资产规模，不等同于并发查询数。
