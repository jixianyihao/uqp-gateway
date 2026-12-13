# UQP 湖仓平台的租户、资源与权限

<a id="product-scope"></a>

## 0. 谁在用什么

UQP 为企业内部团队提供自助分析、数据开发和统一治理。Workspace 管理分析资产和作业，Console 管理租户、资源和审批。用户还可以通过接入 bd-cli 的智能体提问，把查询保存到本人工作台。各入口按实际访问者的身份检查权限。

| 要解决的问题 | 谁来管理 | 如何判定 |
| --- | --- | --- |
| 我能看到哪条查询、能编辑哪个作业 | Workspace 的资产所有者和获授权的管理者 | 当前租户、项目成员资格和资产授权。作业编辑、运行、日志访问分别检查。 |
| 我能读订单表、写日报表吗 | 企业权限中心 | 个人账号可有多个数据角色。每张源表须命中 READ，每张写入目标表须命中 WRITE，读和写可以由不同角色满足。只读入口始终拒绝写入。 |
| 查询用哪个集群、占多少额度 | Console 中的平台和租户管理员 | Trino 按租户匹配资源组和路由，Workspace 的 Spark Connect 通道单独检查 Spark 配额。 |
| 作业什么时候运行、使用什么算力 | Workspace 提交作业，企业 Airflow 调度 | 生产沿用企业已有 DAG 和 Kubernetes 原生 Spark。任务交接前的表授权与交接后的执行责任见[交接设计](architecture/airflow-integration.md)。 |

[平台架构与执行路径](unified-query-gateway-design.md#architecture-overview) · [分析与作业的实际表权限](table-authorization.md) · [作业访问手册](workspace-job-access.md) · [租户角色与数据权限规格书](architecture/workspace-permissions.md)

## 1. 一条查询的完整流程

团队共享“各渠道客单价”查询时，分享的是查询定义。接收人在 Workspace 打开后，工作台先核对查看资格。点击只读运行后，分析网关按执行人检查查询涉及的表，再按租户资源组和路由选择 Trino 集群。获准查看定义不会继承作者的表权限、执行结果或计算额度。

同一账号也可以从 bd-cli 读取和运行该查询。智能体以个人身份只读分析，个人资产接口拒绝共享服务账号。详见[跨端分析](workspace-cli.md)和[执行链路](unified-query-gateway-design.md#query-sequence)。

---

## 2. 术语表

| 标准名称 | 代码 / 表字段 | 一句话定义 | 在控制台哪里配 | 谁能改 |
| --- | --- | --- | --- | --- |
| **分析入口** | `entry=analytic` | 通过分析网关执行 Trino SQL | 系统运维 → 入口允许网段 | 平台管理员 |
| **工作台** | `uqp-workspace` | 管理当前租户中的分析资产、作业、运行记录和日志访问 | Workspace | 按资产和动作授权 |
| **分析网关** | `uqp-gateway` | 负责 Trino 身份和授权检查、资源组匹配、并发占位与路由 | Helm 或 GitOps | 运维与平台管理员 |
| **企业数据角色** | `dataRoles` | 由企业权限中心授予，用于表读写判定。资源组也可用其匹配规则，匹配本身不授予表权限 | 企业权限中心 | 企业数据授权负责人 |
| **独占网关** | `uqp_tenant_gateway` / `uqp.owner-tenant` | 特定租户按需使用的独立分析网关。新增部门可继续共用现有部署 | 租户管理与 Helm | 平台管理员与运维 |
| **负载类型** | `workload` | 区分人工查询、调度、智能体等来源，用于规则匹配。存量 `SERVING` 字段不代表有在线网关 | 账号管理 | 按账号范围授权 |
| **资源池** | 计算资源登记 | Console 可登记 Trino 计算集群和 Spark Connect 资源。实际使用哪条路径见第 4 节 | 资源池管理 | 平台管理员 |
| **Trino Engine** | `gateway_backend`（单行） | 一个 Trino 计算引擎实例（对应一套 Trino 计算节点） | 资源池管理 → Trino Engine | 平台管理员 |
| **Trino 路由组** | `routing_group` / `trino_group` | 将一组 Trino Engine 归并的逻辑路由标识，资源组与租户允许清单按此引用 | 资源池管理 → Trino Engine | 平台管理员 |
| **Spark Engine** | `uqp_spark_pool` | 一个 Spark Connect 计算池登记项及其总并发上限 | 资源池管理 → Spark Engine | 平台管理员 |
| **历史代理配置** | `uqp_adapter_group` | 对应旧版 Spark Proxy 与 DB Proxy。当前部署没有这些执行服务 | 资源池管理中的兼容项 | 平台管理员 |
| **租户** | `uqp_tenant` | 业务线治理主体，拥有引擎配额、允许清单、归属成员与资源组 | 租户管理 | 平台管理员 |
| **公共租户** | `uqp_tenant.id='public'` | 平台内置兜底租户，未配置部门或个人归属的人员默认归入此租户 | 租户管理 | 平台管理员 |
| **租户归属** | `uqp_tenant_member`（`DEPT` / `PERSON`） | 将部门（自动覆盖下级部门）或个人账号映射到指定租户的规则 | 租户管理 → 成员与归属 | 平台管理员 |
| **允许清单** | `uqp_tenant_allow` | 限制租户可配置的 Trino 路由组和 Spark 资源。分析网关校验 Trino 路由范围 | 租户管理 → 资源与隔离 | 平台管理员 |
| **租户配额** | `trino_quota` / `spark_quota` | Trino 分析与 Workspace 直连 Spark 分别执行配额检查，见第 5 节 | 租户管理 | 平台管理员，租户管理员可申请调整 |
| **资源组** | `uqp_resource_group` | 按租户配置分析查询的并发、用量、单查询上限和 Trino 路由目标 | 资源池管理或我的资源 | 平台管理员及有权管理自定义组的租户管理员 |
| **默认资源组** | `uqp_resource_group.is_default=1` | 每个租户唯一的兜底资源组，未命中任何分组规则的查询进入此组 | 资源池管理 → 全平台资源组；租户管理 | 仅平台管理员可改与切换 |
| **自定义资源组** | `uqp_resource_group.is_default=0` | 租户在默认资源组之外按场景（如 ETL、Agent）拆分的子资源组，额度受租户配额与默认组约束 | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员 |
| **分组规则** | `uqp_rg_rule` | 按优先级决定 Trino 查询使用租户内的哪个资源组 | 路由与分组 | 平台管理员或租户管理员 |
| **Trino 路由策略** | `uqp_trino_routing_policy` | 控制 Trino 动态路由模式的平台策略：关闭（`OFF`）、影子对比（`SHADOW`）、灰度切流（`CANARY`）、全量启用（`ACTIVE`） | 路由与分组 → 路由策略 | 平台管理员 |
| **Trino Engine 保护上限** | `uqp_trino_backstop` | 写入单个 Trino Engine 自身兜底队列的总并发、排队与内存上限（底层通过 Trino 原生资源组 `global/analytic/serving/other` 实现） | 资源池管理 → Trino Engine | 平台管理员 |
| **临时提额** | `uqp_quota_override`（`resource_group` 不为空） | 针对资源组（或组内单账号）临时提高并发或用量上限的有时效覆盖 | 租户管理 / 我的资源 | 平台管理员 / 租户管理员（不越界） |
| **临时额外并发** | `uqp_quota_override`（`tenant` 级） | 经审批签发的租户级临时额外 Trino/Spark 并发名额（可全租户共享或指定单账号） | 审批与变更 / 我的资源 | 租户管理员申请，平台管理员审批 |
| **租户配额调整** | `uqp_approval_request`（`kind=TENANT_QUOTA`） | 申请调整租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限的审批单 | 审批与变更 / 我的资源 | 租户管理员申请，平台管理员审批 |
| **查询安全红线** | `uqp_query_ceiling` / `uqp_tenant_query_ceiling` | 分析查询最长运行时间的全局与租户限制 | 查询安全红线 | 平台管理员 |
| **历史直连保护** | `uqp_guard_rule` / `uqp_adapter_cap` | 旧版代理的直连保护规则和实例并发。不会改变 Trino Catalog 或 Workspace 的运行限制 | 存量配置 | 平台管理员 |
| **Trino 累计 CPU 时长** | `cpu_1d_sec` / `cpu_7d_sec`（Redis `cpu`） | 资源组或单账号在今日 / 近 7 天累计消耗的 Trino CPU 时长 | 资源组编辑；用量审计 | 平台管理员 / 租户管理员 |
| **历史 Spark 占池时长** | `spark_1d_sec` / `spark_7d_sec` | 来自旧代理完成事件，不能据此推算 Workspace 直连用量或 Kubernetes Spark 的执行器 CPU | 用量审计 | 管理员按范围查看 |
| **占位** | Redis `uqp:slot:p:{id}` / `uqp:slot:q:{id}` 及对应 ZSET | 分析网关在 Redis 中为运行中业务查询登记的并发槽位记录 | 用量审计（查看与强制释放） | 网关自动管理，管理员可强制释放 |
| **用量清零** | `POST /api/v1/usage/reset` | 清除指定资源组（或单账号）今日或近 7 天的 Trino CPU / Spark 累计用量计数 | 用量审计；概览 | 平台管理员 / 租户管理员（本租户） |
| **强制释放并发** | `POST /api/v1/slots/release` | 手动释放异常滞留的已绑定查询占位（仅限已绑定 `queryId`，`p_` 开头 60 秒自动过期） | 用量审计 | 平台管理员 |
| **平台管理员** | `platformAdmin=true` | 拥有全平台资源池、租户、数据源、查询安全红线、审批与系统运维全部权限的管理员 | Console 配置 | 平台运维 |
| **租户管理员** | `uqp_tenant_admin` | 管理所属租户的自定义资源组、分组规则、服务账号、用量审计与提交审批申请的管理员 | 租户管理 → 成员与归属 | 平台管理员指定 |
| **服务账号** | `uqp_service_account` | 绑定租户与负载类型的非个人身份。不能代个人调用 Workspace 查询资产接口 | 账号管理 | 平台管理员或租户管理员 |
| **Token** | `uqp_sa_token`（`standard` / `trusted`） | 签发给服务账号的三段式 JWT 凭证；`standard` 为常规长期凭据，`trusted` 为受限短期凭据（上限 7 天） | 账号管理 → 服务账号 | 平台管理员 / 租户管理员 |
| **个人 Token 吊销** | `uqp_person_revocation` | 按个人账号设定吊销时间点，早于该时间点签发且未过期的个人 Token 全部失效 | 账号管理 → 按人吊销 | 仅平台管理员 |
| **在线服务数据源授权** | `uqp_serving_grant` | 保留历史在线服务授权记录，当前部署不提供该独立执行入口 | 账号管理 | 平台管理员 |
| **入口允许网段** | `uqp_allowed_network` | 分析入口的客户端网段限制。在线入口的存量字段见第 6 节 | 系统运维 | 平台管理员 |

---

## 3. 定租户与定资源组

### 3.1 定租户

控制台与分析网关按以下顺序确定租户。[控制台归属解析](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TenantResolver.java) · [网关设计](unified-query-gateway-design.md)

1. **服务账号**：直接使用 `uqp_service_account.tenant`（缺失时回退 `public`）。
2. **个人账号（个人归属优先）**：查 `uqp_tenant_member` 中 `kind='PERSON'` 的精确匹配。
3. **个人账号（部门归属次之）**：沿企业身份 `deptPath`（从根部门到本人直属部门）**从最深（直属）向上遍历**，命中 `kind='DEPT'` 的首条映射即确定租户（因此绑定上级部门会自动覆盖其所有下级部门，且子部门映射优先于上级部门）。
4. **兜底**：以上均未命中时，归入「公共租户」（`public`）。

公共租户为系统内置，禁止删除或指派租户管理员。租户用于管理成员和配额，部门用于确定成员归属。多个部门可以映射到同一租户。项目协作还要单独设置成员和作业授权。

### 3.2 定资源组与临时提额

实现与代码位置：[ResourceGroupMatcher.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/policy/ResourceGroupMatcher.java)（网关）与 [ResourceGroupMatcher.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/policy/ResourceGroupMatcher.java)（控制台试算镜像）：

1. **租户隔离匹配**：仅所属资源组属于当前租户的「分组规则」参与匹配，其他租户的规则与默认资源组绝不生效。
2. **匹配顺序**：按 `priority` 升序排列，同优先级按规则 `id` 升序排列，**首条命中的规则即决定资源组**。
3. **规则条件逻辑（AND / OR 语义）**：
   - **不同维度之间为 AND**（6 个条件维度全部满足才算命中）：账号（`accounts`）、负载类型（`workloads`）、数据源（`dataSources`）、数据角色（`dataRoles`）、部门（`depts`）、时间段（`timeWindows`）。
   - **同一维度内部为 OR**（命中列表中任一项即可），列表为空表示“不限该维度”。
   - **部门包含下级**：`depts` 中只要有任一部门出现在用户的 `deptPath` 中即命中。
   - **时间段时区与跨午夜**：`timeWindows` 按东八区（`+08:00`）本地时间判断，支持跨午夜区间（如 `22:00-06:00`，满足 `now >= 22:00 || now <= 06:00`）。
4. **兜底与拒单**：无任何规则命中时，进入本租户 `is_default=1` 的「默认资源组」（若异常配置了多个默认组，按名称字典序取第一个保证多 Pod 决策一致）；若本租户没有任何默认资源组，网关直接拒绝查询并返回 **`503 RESOURCE_GROUP_NOT_CONFIGURED`**。
5. **临时提额叠加**：命中资源组后，将当前未过期（`expires_at > now`）的本组「临时提额」（`uqp_quota_override`）按 `id` 升序依次叠加覆盖（组级与匹配当前账号的账号级覆盖均生效，大 `id` 覆盖小 `id` 的同字段）。

---

## 4. 按数据源引擎选目标

| 请求 | 目标与限制 |
| --- | --- |
| Workspace、bd-cli、智能体提交 Trino SQL | 分析网关根据数据源和路由选择 Trino。外部数据库应先挂载为 Trino Catalog。使用对应的 Trino SQL 语法。 |
| Workspace 直接执行 Spark SQL | 通过已配置的 Spark Connect 服务，使用独立的连接、表标识映射和租户并发限制。 |
| 企业批处理 | 由企业 Airflow 调用现有执行环境。原生 Kubernetes Spark 作业的资源由企业侧配置。 |

[分析网关](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)拒绝直接指定非 Trino 类型执行，返回 `TRINO_ONLY`。在 Console 中登记 MySQL、Doris 或 ClickHouse 记录不会替 Trino 创建 Catalog。一个数据库通过 Trino Catalog 被访问时，执行 SQL 的引擎仍是 Trino。

---

## 5. 分层限额（分析入口）

分析网关限制 Trino 查询，Workspace 管理直连 Spark 的并发。两者的计数和限额不通用。

元数据探测与业务查询的并发占位规则不同。容量验证要使用代表性的业务 SQL。仅执行 `SELECT 1` 无法证明业务表权限、路由和用量限制符合预期。

### 5.1 资源组按引擎独立并发机制（Flyway V8）

迁移 `V8__per_engine_rg_concurrency.sql` 为不同引擎保留独立字段。当前网关按 Trino 维度执行准入。保留其他字段和旧键清理逻辑用于兼容历史记录。
- **表字段**：`uqp_resource_group`（及 `uqp_quota_override`）新增 6 个可空字段：`trino_max_concurrency`、`trino_max_concurrency_per_account`、`spark_max_concurrency`、`spark_max_concurrency_per_account`、`db_max_concurrency`、`db_max_concurrency_per_account`（`0` 或 API 返回 `null` 表示本层不限）。
- **兼容回退**：若某行某引擎字段为空（例如滚动升级期间的旧数据），`ResourceGroupMeta.maxConcurrencyFor(engine)` 与 `maxConcurrencyPerAccountFor(engine)` 自动回退到旧字段 `max_concurrency` / `max_concurrency_per_account`。
- **Redis 键布局**（同属 `{rg}` Cluster 哈希槽，保持单脚本原子性）：
  - 组并发 ZSET：`uqp:conc:rg_z:{<rg>}:<engine>`（`engine` 为 `trino` / `spark` / `db`）
  - 单账号并发 ZSET：`uqp:conc:acct_z:{<rg>}:<engine>:<account>`
  - Slot 记录哈希字段追加 `rgEngine`，滚动升级期间对无 `rgEngine` 的旧槽位兼容清理旧键 `uqp:conc:rg_z:{<rg>}` 与 `uqp:conc:acct_z:{<rg>}:<account>`。

### 5.2 Trino 查询分层限额（分析入口）

| 层级顺序 | 配置项 | 在哪配 | 谁能改 | 超限表现（错误码 / 排队） |
| --- | --- | --- | --- | --- |
| **1. 资源组并发** | `trinoMaxConcurrency`（全组）、`trinoMaxConcurrencyPerAccount`（每账号） | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员（仅自定义组，上限受租户 Trino 配额约束） | 网关拒单 `429`（`Retry-After: 5`），错误码 `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` |
| **2. 资源组用量** | 今日 / 近 7 天「Trino 累计 CPU 时长」（全组 / 每账号） | 同上 | 同上（自定义组不可突破默认组上限） | 网关拒单 `429`，错误码 `CPU_1D` / `CPU_7D` / `ACCOUNT_CPU_1D` / `ACCOUNT_CPU_7D`（返回 `resetAt`） |
| **3. 租户配额** | 租户 Trino 并发总配额 + 生效中的「临时额外并发」 | 租户管理；审批与变更 | 平台管理员（租户管理员可走审批申请） | 网关拒单 `429`（`Retry-After: 5`），错误码 `TENANT_QUOTA_FULL` |
| **4. Trino Engine 保护上限** | 单个 Trino Engine 的 `global` / `analytic` / `serving` / `other` 最大并发、排队数与内存（底层由 Trino 原生资源组执行） | 资源池管理 → Trino Engine | 仅平台管理员 | **网关不拒单**，由 Trino Engine 内部排队；超过排队上限时由 Trino 拒单 |
| **5. 单查询上限** | 运行时长优先使用租户上限，未配置时使用全局默认值，再与资源组上限取较小值。CPU 时长、扫描量和内存按资源组设置下发 Trino 会话属性 | 查询安全红线 + 资源组单查询上限 | 红线仅平台管理员；资源组单查询可由租户管理员收紧 | Trino Engine 在执行超过阈值时终止查询报错 |

### 5.3 Workspace 直连 Spark 的限制

[直连客户端](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/SparkEtlClient.java)取租户 Spark 配额和工作台配置并发上限中的较小值。有效额度为零时拒绝执行。表授权通过后，工作台使用 Redis 记录租户运行槽位，已满时返回 `SPARK_ETL_CONCURRENCY_FULL`。

注意实际边界。当前实现分开读取占用数和写入槽位，并发请求可能同时通过检查。未接入 Redis 或槽位操作异常时，跨副本计数也无法提供严格上限。该计数不代表企业 Airflow 中正在运行的 Kubernetes Spark 任务数。

<a id="6-在线入口流程"></a>
<a id="6-高级扩展在线入口流程可选"></a>

## 6. 旧版代理与在线入口

历史版本曾将 Spark 和外部数据库请求转给独立代理，并为服务账号配置在线只读网关。当前核心 Chart 部署分析网关、Console 和用量计量服务。独立在线网关、Spark Proxy、DB Proxy 和外部 SQL Parser 已退出当前部署。

排查旧配置时，先确认请求实际经过的服务。旧凭据、代理组或快照表的存在只说明保留了配置结构。新接入按第 4 节选择计算路径，外部报表服务需要独立评估其入口和服务要求。

---

## 7. 提额与审批

租户管理员在「我的资源」提交申请，可在审批前撤回。平台管理员批准或驳回，需交付的申请还须登记交付结果。可按申请核对 `uqp_console_audit` 的操作记录。

### 7.1 四类审批申请处理行为

[审批接口实现](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ApprovalHandler.java)区分配置已变更与实际资源交付。

| 申请类型（`kind`） | 中文名称 | 批准后控制台是否自动生效 | 批准后状态与后续动作 |
| --- | --- | --- | --- |
| `TENANT_QUOTA` | 租户配额调整 | **自动生效** | 自动更新租户 Trino/Spark 配额、VIP 等级与默认资源组并发上限 → 状态变为 `APPROVED`（已生效） |
| `TENANT_EXTRA_CONCURRENCY` | 临时额外并发 | **自动生效** | 自动签发租户级临时额外并发记录（`uqp_quota_override`）→ 状态变为 `APPROVED`（已生效） |
| `RESOURCE_ISOLATION` | 隔离等级调整 | 更新策略标签 | 需要专用资源时进入 `DELIVERY_PENDING`，由运维核实部署并登记交付。当前专用网关支持分析入口。 |
| `RESOURCE_SCALE` | 资源池扩容 | 已登记 Spark 资源可更新配置上限 | 实际算力由计算平台提供。其他需要人工交付的申请保持 `DELIVERY_PENDING`，经办人核实后确认。 |

### 7.2 三种提额方式对比

| 方式 | 发起人 | 是否需要审批 | 作用范围 | 生效位置 |
| --- | --- | --- | --- | --- |
| **临时提额** | 平台管理员 / 租户管理员 | 直接生效。租户管理员仅可操作本租户的自定义资源组，上限受租户配额与默认组约束 | 单个资源组或组内单账号的并发 / 用量上限 | 租户管理 / 我的资源 → 临时提额 |
| **临时额外并发** | 租户管理员发起（平台管理员亦可直接签发） | **需要平台管理员审批** | 整个租户的 Trino 或 Spark 并发配额（可全租户共享或指定单账号，带有效时长） | 我的资源发起 → 审批与变更批准 |
| **租户配额调整** | 租户管理员发起（平台管理员亦可直接编辑租户） | **需要平台管理员审批** | 长期修改租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限 | 我的资源发起 → 审批与变更批准 |

---

## 8. 角色与权限矩阵

下表只描述 Console 管理职责。检查 Workspace 资产访问、企业数据角色和调度执行身份时，另见[角色与数据权限规格书](architecture/workspace-permissions.md)和[现行访问规则](workspace-job-access.md)。管理员身份不会自动授予业务表权限或作业内容访问权。

| 能力 / 页面 | 平台管理员 | 租户管理员 |
| --- | --- | --- |
| **概览** | 全平台汇总、租户一览、资源组实时水位 | 仅所管租户配额、水位与待办 |
| **租户管理** | 全部租户增删改、配额、归属成员、租户管理员配置 | **不可访问**（重定向至概览） |
| **我的资源** | 可访问，通常使用租户管理 | 查看所管租户的配额、隔离状态、独占入口地址，管理自定义资源组和组内临时提额，提交审批申请。公共租户 `public` 不向租户管理员开放。 |
| **资源池管理** | 管理 Trino 资源、保护上限、Spark 资源登记、资源组及存量代理记录 | 不可访问 |
| **默认资源组** | 可编辑、可切换默认资源组 | 只读。直接改默认组配额或切换默认组返回 `403 PLATFORM_ADMIN_ONLY`，对默认组临时提额返回 `403 DEFAULT_RG_PROTECTED`。长期调整通过配额申请办理。 |
| **自定义资源组** | 全平台任意租户增删改与跨租户迁移 | 仅本租户增删改（不得超过租户各引擎配额、不得超过默认组用量/DB 上限，最多受子队列上限约束） |
| **路由与分组** | 配置 Trino 路由策略（关闭/影子/灰度/全量）+ 试算 + 全平台分组规则 | 只读查看 Trino 路由策略，管理**本租户**的分组规则与试算 |
| **数据源管理** | 登记数据源、权限标识和租户配置，维护存量绑定 | 无管理权限，配置规则时可查看获准的数据源信息 |
| **账号管理** | 管理服务账号、个人凭据吊销及归属查询，维护存量在线授权 | 管理本租户服务账号与普通令牌，可查看本租户成员归属 |
| **查询安全红线** | 配置全局和租户单查询时长上限，维护历史保护记录 | 不可访问 |
| **用量审计** | 查看全平台实时并发与 1d/7d 用量、用量清零、**强制释放并发** | 仅看本租户用量与本租户用量清零；**不可**强制释放并发、不可看 Spark Engine 全池在跑数 |
| **审批与变更** | 审批申请、确认交付、查看并回滚可回滚的变更记录 | 查看本租户审批及变更记录、撤回待审申请。审批和确认交付由平台管理员办理。 |
| **系统运维** | 查看运行状态、配置分析入口允许网段 | 不可访问 |

[资源组修改校验](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ResourceGroupHandler.java) · [临时提额校验](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/QuotaOverrideHandler.java)

---

<a id="9-已生效-vs-仅声明诚实现状"></a>

## 9. 从配置到执行的边界

| 设置 | 当前生效范围 | 验证方法 |
| --- | --- | --- |
| 租户归属与资源组匹配 | Console 试算和 Trino 分析网关 | 比对账号、部门路径、数据角色、查询时段和实际命中资源组。 |
| 数据角色 | 企业表授权。资源组规则也可引用角色标识 | 用同一表分别验证查询和写入。资源组命中不能替代表授权。 |
| 独占分析网关 | 平台支持按需配置。需运维完成部署与入口绑定 | 核实共享和专用入口对目标租户的实际准入结果。仅有资源隔离审批记录不足以证明部署完成。 |
| Trino 并发和用量 | 分析网关、Redis、计量服务和 Trino 集群 | 选择业务表查询，核对运行中的槽位及完成事件产生的用量。 |
| Spark 资源 | 工作台读取租户 Spark 配额，直连端点与并发上限由工作台配置 | 分别核实 Spark Connect 的租户限制和 Airflow 作业实际申请的资源。 |
| 旧代理、在线入口字段 | 保留配置和审计历史 | 当前部署不含这些执行组件。 |

## 10. 控制台页面与概念映射

[Console 操作手册](console-user-manual.md#目录)按管理员职责列出页面。「路由与分组」决定 Trino 分析查询匹配的资源组和路由条件。「我的资源」显示租户可用额度。作业和日志授权在 Workspace 中维护。

## 11. 旧称对照表

| 存量名称 | 现行解释 |
| --- | --- |
| 转发组、Trino 转发组 | Trino 路由组，一组可选 Trino 后端。 |
| 网站网关、在线网关、Serving | 旧版独立在线入口。当前分析网关不提供这条通路。 |
| Spark Proxy、Spark Adapter | 旧版 Spark 代理。Workspace 使用 Spark Connect 直连。 |
| DB Proxy、DB Adapter | 旧版数据库直连代理。当前外部数据库经 Trino Catalog 接入。 |
| Spark 池 | Console 的 Spark 资源登记项。核对实际连接还要查看 Workspace 或调度环境设置。 |

---

## 附录：实现出处索引

| 概念 / 机制 | 核心源码位置 | 数据表 / Redis 键 |
| --- | --- | --- |
| 定租户 | [TenantResolver.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TenantResolver.java)、[UqpProxyInterceptor.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) | `uqp_tenant`、`uqp_tenant_member`、`uqp_service_account` |
| 定资源组与临时提额 | [ResourceGroupMatcher.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/policy/ResourceGroupMatcher.java)、[ResourceGroupHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ResourceGroupHandler.java) | `uqp_resource_group`（V1–V8）、`uqp_rg_rule`、`uqp_quota_override` |
| 按引擎并发占位与计量 | [RedisQuotaManager.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java)、[UsageStore.java](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java) | `uqp:conc:rg_z:{rg}:<engine>`、`uqp:conc:acct_z:{rg}:<engine>:<acct>`、`uqp:conc:tenant_z:{tenant}:<engine>`、`uqp:conc:pool_z:{pool}`、`uqp:usage:rg:{rg}:<meter>:<day>` |
| Trino 路由策略护栏 | [TrinoRoutingPolicyAdapter.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java)、[TrinoRoutingHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/TrinoRoutingHandler.java) | `uqp_trino_routing_policy`、`uqp_tenant_allow`、`gateway_backend` |
| Trino Engine 保护上限 | [TrinoBackstop.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstop.java)、[TrinoBackstopWriter.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstopWriter.java) | `uqp_trino_backstop`、Trino 原生资源组库 |
| 查询安全红线 | [ProtectionHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ProtectionHandler.java)、[UqpProxyInterceptor.java](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) | `uqp_query_ceiling`、`uqp_tenant_query_ceiling`、`uqp_guard_rule`、`uqp_adapter_cap` |
| 工作台直连 Spark | [SparkEtlClient.java](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/SparkEtlClient.java) | 租户 Spark 配额与工作台并发配置 |
| 审批流与交付跟踪 | [ApprovalHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ApprovalHandler.java) | `uqp_approval_request`（V5–V6） |
| 控制台导航与权限边界 | [nav.ts](../uqp-platform/uqp-sql-editor/src/layout/nav.ts)、[AccessGuard.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/auth/AccessGuard.java) | 控制台 React 19 + TypeScript + Vite 7（`uqp-sql-editor/src/governance/`） |
