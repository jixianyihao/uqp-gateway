# UQP 概念与流程框架（术语唯一出处）

## 0. 本文定位

本文是统一多引擎查询平台（UQP）**概念、术语与全链路治理流程的唯一出处（Single Source of Truth）**。

- 所有平台文档、设计说明、控制台界面文案、告警提示与对外沟统一律以本文口径为准。
- 如果其他文档或控制台界面文案与本文存在冲突，**以本文为准**，冲突处视为待修正的缺陷。
- 本文所有运行态行为均对照代码实现核实；**已生效能力**与**仅声明状态**在 [§9](#9-已生效-vs-仅声明诚实现状) 如实区分，不将未闭环配置包装为已生效能力。

---

## 1. 一条查询的完整流程

```mermaid
flowchart TD
  A["客户端发起查询（标准 Trino 协议）"] --> C1["1. 入口允许网段 + 身份认证（个人 Token / 服务账号 JWT）+ 吊销检查"]
  C1 --> C2["2. 定租户（服务账号 / 个人 / 部门 / 公共租户）+ 独占网关校验"]
  C2 --> C3["3. 定资源组（本租户分组规则按优先级匹配，兜底默认资源组）"]
  C3 --> C4["4. 定数据源（cid / catalog）与表级权限 / 只读校验"]
  C4 --> C5{"5. 按数据源引擎选目标"}
  C5 -->|"Trino 数据源"| T1["资源组的 Trino 路由组（可选 Trino 路由策略）→ Trino Engine"]
  C5 -->|"Spark 数据源"| P1["资源组的 Spark Engine → Spark Proxy"]
  C5 -->|"MySQL / Doris / ClickHouse"| D1["数据源绑定的 DB Proxy"]
  T1 --> C6["6. 逐层检查限额并获取 Redis 占位（元数据/探测语句免占位）"]
  P1 --> C6
  D1 --> C6
  C6 --> C7["7. 零拷贝流式执行与翻页（流头 <= 4KB 识别终态即刻释放占位）"]
  C7 --> C8["8. 完成后 Kafka 审计事件 → uqp-usage-meter 累加 1d/7d 用量并兜底释放占位"]
```

### 统一查询端到端步骤（编号说明）

1. **入口与网络准入**：统一查询网关 `uqp-gateway` 先校验客户端来源 IP 是否命中「入口允许网段」。
2. **认证与吊销**：校验个人 Token（SSO 换签）或服务账号 JWT（含 `standard` / `trusted` 等级），并检查服务账号吊销与「个人 Token 吊销」时间点。
3. **定租户与独占网关校验**：解析本次请求归属的业务租户（详见 [§3.1](#31-定租户)），随后执行独占网关双向门禁：独占网关实例拒绝非归属租户（`403 TENANT_GATEWAY_MISMATCH`），共享网关拒绝已交付独占网关的租户并提示独占入口地址（`403 USE_DEDICATED_GATEWAY`）；后续仅在该租户范围内匹配分组规则与扣减租户配额。
4. **定资源组**：在本租户的「分组规则」中按优先级顺序匹配，命中首条规则即确定「资源组」；均未命中则落入本租户的「默认资源组」，并叠加当前有效的「临时提额」（详见 [§3.2](#32-定资源组与临时提额)）。
5. **定数据源与权限校验**：按请求头 `X-Uqp-Data-Source` 或 catalog 解析数据源（`cid`），执行只读策略与表级权限检查。
6. **按数据源引擎选目标**：Trino 数据源按资源组的「Trino 路由组」（可叠加「Trino 路由策略」）选定「Trino Engine」；Spark 数据源按资源组的「Spark Engine」经「Spark Proxy」转发；MySQL / Doris / ClickHouse 按数据源自身绑定的「DB Proxy」转发（详见 [§4](#4-按数据源引擎选目标)）。
7. **逐层限额与占位**：对业务表与非平凡计算查询，在 Redis 按 `{rg}` → `{tenant}` → `{pool}` 顺序原子检查并发与 1 天 / 7 天用量并写入「占位」；同时将单查询运行/扫描/内存/行数限制注入会话或下发给 Proxy（详见 [§5](#5-分层限额分析入口)）。
8. **流式执行与异步计量**：翻页响应全程零拷贝透传，网关窥探流头 ≤ 4KB 识别终态后立即释放占位；Trino 与 Proxy 将完成事件写入 Kafka，`uqp-usage-meter` 幂等累加「今日 / 近 7 天」用量并兜底释放占位。

> **高级扩展**：如需零 PG / 零 Redis 依赖的独立在线只读入口（`uqp-gateway-serving`），详见 [§6 高级扩展：在线入口流程](#6-在线入口流程)；控制台相关选项均默认收口在「高级选项」折叠区内。

---

## 2. 术语表

| 标准名称 | 代码 / 表字段 | 一句话定义 | 在控制台哪里配 | 谁能改 |
| --- | --- | --- | --- | --- |
| **分析入口** | `entry=analytic` | 面向人工查询、调度作业与智能体的查询流量入口，由分析网关承接 | 系统运维 → 入口允许网段 | 平台管理员 |
| **在线入口** | `entry=serving` | 面向在线服务（报表/大屏/数据产品）的查询流量入口，由在线网关承接 | 系统运维 → 入口允许网段 | 平台管理员 |
| **分析网关** | `uqp-gateway`（`uqp.mode=analytic`） | 承接分析入口的网关组件，负责认证、权限、定租户/资源组、Redis 占位与转发 | Helm / GitOps（运行状态页只读） | 运维 / 平台管理员 |
| **在线网关** | `uqp-gateway-serving`（`uqp.mode=serving`） | 承接在线入口的网关组件，零 PG 零 Redis，约每 30 秒拉取 Console 快照运行 | Helm / GitOps（运行状态页只读） | 运维 / 平台管理员 |
| **独占网关** | `uqp_tenant_gateway` / `uqp.owner-tenant` / Helm `dedicatedGateways` | 按租户独立部署的分析网关或在线网关实例，通过双向门禁与共享网关隔离（非本租户报 `403 TENANT_GATEWAY_MISMATCH`，共享侧拒单 `403 USE_DEDICATED_GATEWAY` 并提示独占入口） | Helm `dedicatedGateways`；租户管理 → 资源与隔离；审批与变更 | 运维 / 平台管理员 |
| **负载类型** | `workload`：`ADHOC` / `ETL` / `AGENT` / `SERVING` / `CONSOLE` | 请求的工作负载分类：人工查询（`ADHOC`）、调度作业（`ETL`）、智能体（`AGENT`）、在线服务（`SERVING`）、控制台（`CONSOLE`） | 账号管理 → 服务账号；路由与分组 → 分组规则 | 平台管理员 / 租户管理员 |
| **资源池** | 统称四类计算/代理资源 | Trino Engine、Spark Engine、Spark Proxy、DB Proxy 的总称 | 资源池管理 | 平台管理员 |
| **Trino Engine** | `gateway_backend`（单行） | 一个 Trino 计算引擎实例（对应一套 Trino 计算节点） | 资源池管理 → Trino Engine | 平台管理员 |
| **Trino 路由组** | `routing_group` / `trino_group` | 将一组 Trino Engine 归并的逻辑路由标识，资源组与租户允许清单按此引用 | 资源池管理 → Trino Engine | 平台管理员 |
| **Spark Engine** | `uqp_spark_pool` | 一个 Spark Connect 计算池登记项及其总并发上限 | 资源池管理 → Spark Engine | 平台管理员 |
| **Proxy 组** | `uqp_adapter_group`（审计类型 `adapter-group`） | Spark Proxy 与 DB Proxy 的统称，对应 K8s Deployment + Headless Service，可在控制台直接登记（`POST /api/v1/adapter-groups`）、配置与删除 | 资源池管理 → Spark Engine / DB Proxy | 平台管理员 |
| **Spark Proxy** | `uqp_adapter_group`（`kind=SPARK`，`uqp-spark-adapter`） | 承接分析入口 Spark 查询并转译至 Spark Connect 的无 Redis 代理组 | 资源池管理 → Spark Engine | 平台管理员 |
| **DB Proxy** | `uqp_adapter_group`（`kind=DB`，`uqp-db-adapter`） | 直连 MySQL / Doris / ClickHouse 的无 Redis 代理组，分分析入口与在线入口实例 | 资源池管理 → DB Proxy | 平台管理员 |
| **租户** | `uqp_tenant` | 业务线治理主体，拥有引擎配额、允许清单、归属成员与资源组 | 租户管理 | 平台管理员 |
| **公共租户** | `uqp_tenant.id='public'` | 平台内置兜底租户，未配置部门或个人归属的人员默认归入此租户 | 租户管理 | 平台管理员 |
| **租户归属** | `uqp_tenant_member`（`DEPT` / `PERSON`） | 将部门（自动覆盖下级部门）或个人账号映射到指定租户的规则 | 租户管理 → 成员与归属 | 平台管理员 |
| **允许清单** | `uqp_tenant_allow`（`TRINO` / `SPARK`） | 租户可使用的 Trino 路由组与 Spark Engine 白名单 | 租户管理 → 资源与隔离 | 平台管理员 |
| **租户配额** | `trino_quota` / `spark_quota` | 租户在 Trino Engine 与 Spark Engine 上各自允许同时运行的总查询并发上限 | 租户管理 → 配额与资源组 | 平台管理员（租户管理员可申请调整） |
| **资源组** | `uqp_resource_group` | 租户内的分析查询治理单元，配置按引擎并发、累计用量、单查询上限与目标计算引擎 | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员（仅自定义资源组） |
| **默认资源组** | `uqp_resource_group.is_default=1` | 每个租户唯一的兜底资源组，未命中任何分组规则的查询进入此组 | 资源池管理 → 全平台资源组；租户管理 | 仅平台管理员可改与切换 |
| **自定义资源组** | `uqp_resource_group.is_default=0` | 租户在默认资源组之外按场景（如 ETL、Agent）拆分的子资源组，额度受租户配额与默认组约束 | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员 |
| **分组规则** | `uqp_rg_rule` | 决定分析入口的 Trino / Spark / 直连 DB 查询落入本租户哪个资源组的优先级匹配规则 | 路由与分组 → 分组规则；租户管理 | 平台管理员 / 租户管理员 |
| **Trino 路由策略** | `uqp_trino_routing_policy` | 控制 Trino 动态路由模式的平台策略：关闭（`OFF`）、影子对比（`SHADOW`）、灰度切流（`CANARY`）、全量启用（`ACTIVE`） | 路由与分组 → 路由策略 | 平台管理员 |
| **Trino Engine 保护上限** | `uqp_trino_backstop` | 写入单个 Trino Engine 自身兜底队列的总并发、排队与内存上限（底层通过 Trino 原生资源组 `global/analytic/serving/other` 实现） | 资源池管理 → Trino Engine | 平台管理员 |
| **临时提额** | `uqp_quota_override`（`resource_group` 不为空） | 针对资源组（或组内单账号）临时提高并发或用量上限的有时效覆盖 | 租户管理 / 我的资源 | 平台管理员 / 租户管理员（不越界） |
| **临时额外并发** | `uqp_quota_override`（`tenant` 级） | 经审批签发的租户级临时额外 Trino/Spark 并发名额（可全租户共享或指定单账号） | 审批与变更 / 我的资源 | 租户管理员申请，平台管理员审批 |
| **租户配额调整** | `uqp_approval_request`（`kind=TENANT_QUOTA`） | 申请调整租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限的审批单 | 审批与变更 / 我的资源 | 租户管理员申请，平台管理员审批 |
| **查询安全红线** | `uqp_query_ceiling` + `uqp_tenant_query_ceiling` + `uqp_guard_rule` | 平台单查询最长运行上限（全局默认 / 租户覆盖）与直连库保护规则的合称 | 查询安全红线 | 仅平台管理员 |
| **直连库保护规则** | `uqp_guard_rule` | 保护直连数据库（MySQL / Doris / ClickHouse）的单查询最长运行、最多返回行数、最多返回数据量与单实例并发上限 | 查询安全红线 | 仅平台管理员 |
| **单实例并发上限** | `uqp_adapter_cap` / `max_concurrency_per_instance` | 单个 Spark Proxy 或 DB Proxy 实例针对特定数据源（或 `*`）允许同时执行的查询上限 | 资源池管理 → Spark Engine / DB Proxy；查询安全红线 | 仅平台管理员 |
| **Trino 累计 CPU 时长** | `cpu_1d_sec` / `cpu_7d_sec`（Redis `cpu`） | 资源组或单账号在今日 / 近 7 天累计消耗的 Trino CPU 时长 | 资源组编辑；用量审计 | 平台管理员 / 租户管理员 |
| **Spark 累计占池时长** | `spark_1d_sec` / `spark_7d_sec`（Redis `spark`） | 资源组或单账号在今日 / 近 7 天累计占用 Spark Engine 的时长 | 资源组编辑；用量审计 | 平台管理员 / 租户管理员 |
| **占位** | Redis `uqp:slot:p:{id}` / `uqp:slot:q:{id}` 及对应 ZSET | 分析网关在 Redis 中为运行中业务查询登记的并发槽位记录 | 用量审计（查看与强制释放） | 网关自动管理，管理员可强制释放 |
| **用量清零** | `POST /api/v1/usage/reset` | 清除指定资源组（或单账号）今日或近 7 天的 Trino CPU / Spark 累计用量计数 | 用量审计；概览 | 平台管理员 / 租户管理员（本租户） |
| **强制释放并发** | `POST /api/v1/slots/release` | 手动释放异常滞留的已绑定查询占位（仅限已绑定 `queryId`，`p_` 开头 60 秒自动过期） | 用量审计 | 平台管理员 |
| **平台管理员** | `platformAdmin=true` | 拥有全平台资源池、租户、数据源、查询安全红线、审批与系统运维全部权限的管理员 | Console 配置 | 平台运维 |
| **租户管理员** | `uqp_tenant_admin` | 管理所属租户的自定义资源组、分组规则、服务账号、用量审计与提交审批申请的管理员 | 租户管理 → 成员与归属 | 平台管理员指定 |
| **服务账号** | `uqp_service_account` | 面向调度作业、智能体或在线服务的非个人身份账号（`svc_` 开头），绑定固定租户与负载类型 | 账号管理 → 服务账号 | 平台管理员 / 租户管理员 |
| **Token** | `uqp_sa_token`（`standard` / `trusted`） | 签发给服务账号的三段式 JWT 凭证；`standard` 为常规长期凭据，`trusted` 为受限短期凭据（上限 7 天） | 账号管理 → 服务账号 | 平台管理员 / 租户管理员 |
| **个人 Token 吊销** | `uqp_person_revocation` | 按个人账号设定吊销时间点，早于该时间点签发且未过期的个人 Token 全部失效 | 账号管理 → 按人吊销 | 仅平台管理员 |
| **在线服务数据源授权** | `uqp_serving_grant` | 授予 `SERVING` 负载类型服务账号可经在线入口查询指定数据源（`cid`）的白名单 | 账号管理 → 服务账号 | 仅平台管理员 |
| **入口允许网段** | `uqp_allowed_network`（`analytic` / `serving`） | 分别控制分析入口与在线入口允许接入的客户端 CIDR 白名单 | 系统运维 → 入口允许网段 | 仅平台管理员 |

---

## 3. 定租户与定资源组

### 3.1 定租户

实现与代码位置：控制台 [TenantResolver.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TenantResolver.java) 与分析网关保持完全一致（见 LLD §11.2）：

1. **服务账号**：直接使用 `uqp_service_account.tenant`（缺失时回退 `public`）。
2. **个人账号（个人归属优先）**：查 `uqp_tenant_member` 中 `kind='PERSON'` 的精确匹配。
3. **个人账号（部门归属次之）**：沿企业身份 `deptPath`（从根部门到本人直属部门）**从最深（直属）向上遍历**，命中 `kind='DEPT'` 的首条映射即确定租户（因此绑定上级部门会自动覆盖其所有下级部门，且子部门映射优先于上级部门）。
4. **兜底**：以上均未命中时，归入「公共租户」（`public`）。

### 3.2 定资源组与临时提额

实现与代码位置：[ResourceGroupMatcher.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/policy/ResourceGroupMatcher.java)（网关）与 [ResourceGroupMatcher.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/policy/ResourceGroupMatcher.java)（控制台试算镜像）：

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

分析入口根据数据源的 `engine` 类型采用不同的目标解析路径：

| 数据源引擎 | 目标解析链路 | 决定位置 |
| --- | --- | --- |
| **Trino** | 数据源（`cid`）→ 当前「资源组」的 `trino_group`（Trino 路由组）→（可选叠加「Trino 路由策略」动态路由，受租户允许清单护栏约束）→ 组内健康的 **Trino Engine** | **按资源组决定** |
| **Spark** | 数据源（`cid`）→ 当前「资源组」的 `spark_pool`（Spark Engine）→ 关联该 Spark Engine 的 **Spark Proxy**（经 Headless Service 发现实例）→ Spark Connect | **按资源组决定** |
| **MySQL / Doris / ClickHouse** | 数据源（`cid`）→ 数据源自身绑定的 `adapterGroupAnalytic`（分析入口 **DB Proxy**，校验独占归属 `owner_tenant`）→ 业务数据库 | **按数据源决定** |

**为什么 Trino / Spark 按资源组选目标，而直连 DB 按数据源选目标？**
- Trino 与 Spark 是**计算层与数据层分离**的多租户共享/弹性计算引擎：同一个湖仓数据源，不同租户或不同场景（例如 `ADHOC` 对比 `ETL`）需要路由到不同规格的 Trino 路由组或 Spark Engine 实现算力隔离，因此绑定在「资源组」上。
- MySQL / Doris / ClickHouse 是**存算一体的业务数据库实例**：一个 `cid` 本身就对应确定的物理库地址与只读连接凭据，其网络可达性与凭据拉取权限绑定在具体 DB Proxy 上（共享 DB Proxy 或该租户的独占 DB Proxy），因此直接绑定在「数据源」上。

---

## 5. 分层限额（分析入口）

分析入口对不同引擎采用**独立的分层限额链**，任一层触发上限即拒绝或排队。

> **免占位豁免语句**：对照 [UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)（L849–855），`SHOW`、`DESCRIBE`、系统表 schema 探测，以及租户配额大于 0 时的平凡常量探测（如 `SELECT 1`）**不占用并发占位、不扣减并发配额**；业务表查询、非平凡计算（如 `UNNEST` / 递归 CTE / 函数 / JOIN）以及零配额租户的查询必须获取占位。

### 5.1 资源组按引擎独立并发机制（Flyway V8）

从数据库迁移 **`V8__per_engine_rg_concurrency.sql`** 起，资源组并发按引擎独立拆分，避免轻量 DB 查询、Trino 分析与重型 Spark 作业互相挤占：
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
| **5. 单查询上限** | 最长运行取 `min(资源组值, 租户覆盖, 全局默认)`；CPU 时长 / 扫描量 / 内存按资源组设置下发 Trino 会话属性 | 查询安全红线 + 资源组单查询上限 | 红线仅平台管理员；资源组单查询可由租户管理员收紧 | Trino Engine 在执行超过阈值时终止查询报错 |

### 5.3 Spark 查询分层限额（分析入口）

| 层级顺序 | 配置项 | 在哪配 | 谁能改 | 超限表现（错误码 / 排队） |
| --- | --- | --- | --- | --- |
| **1. 资源组并发** | `sparkMaxConcurrency`（全组）、`sparkMaxConcurrencyPerAccount`（每账号） | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员（仅自定义组，上限受租户 Spark 配额约束） | 网关拒单 `429`（`Retry-After: 5`），错误码 `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` |
| **2. 资源组用量** | 今日 / 近 7 天「Spark 累计占池时长」（全组 / 每账号） | 同上 | 同上 | 网关拒单 `429`，错误码 `SPARK_1D` / `SPARK_7D` / `ACCOUNT_SPARK_1D` / `ACCOUNT_SPARK_7D`（返回 `resetAt`） |
| **3. 租户配额** | 租户 Spark 并发总配额 + 生效中的「临时额外并发」 | 租户管理；审批与变更 | 平台管理员（租户管理员可走审批申请） | 网关拒单 `429`（`Retry-After: 5`），错误码 `TENANT_QUOTA_FULL` |
| **4. Spark Engine 并发上限** | `uqp_spark_pool.max_concurrency`（未登记时网关默认 `DEFAULT_SPARK_POOL_CAP = 20`） | 资源池管理 → Spark Engine | 仅平台管理员 | 网关拒单 `429`（`Retry-After: 5`），错误码 `POOL_FULL` |
| **5. Spark Proxy 单实例并发上限** | `uqp_adapter_cap`（未配置时默认 `SPARK_DEFAULT_INSTANCE_CAP = 20`） | 资源池管理 → Spark Engine（Spark Proxy 单实例并发上限） | 仅平台管理员 | Spark Proxy 实例级限流拒绝 |
| **6. 单查询最长运行** | `min(资源组 Spark 最长运行, 租户覆盖, 全局默认)` | 查询安全红线 + 资源组单查询上限 | 红线仅平台管理员；资源组可收紧 | Spark Proxy 超时取消作业 |

### 5.4 直连 DB 查询分层限额（分析入口：MySQL / Doris / ClickHouse）

| 层级顺序 | 配置项 | 在哪配 | 谁能改 | 超限表现（错误码 / 排队） |
| --- | --- | --- | --- | --- |
| **1. 资源组并发** | `dbMaxConcurrency`（全组）、`dbMaxConcurrencyPerAccount`（每账号）；**不计累计用量** | 资源池管理 → 全平台资源组；租户管理 / 我的资源 | 平台管理员 / 租户管理员（自定义组不可突破默认组 DB 上限） | 网关拒单 `429`（`Retry-After: 5`），错误码 `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` |
| **2. 租户配额** | **无租户配额**（DB 查询不占租户 Trino / Spark 配额） | — | — | 不适用 |
| **3. DB Proxy 单实例并发上限** | `uqp_adapter_cap`（优先）或直连库保护规则 `maxConcurrencyPerInstance`（未配置时默认规则 `DEFAULT_GUARD_RULE` 为 `10`） | 资源池管理 → DB Proxy；查询安全红线 | 仅平台管理员 | DB Proxy 实例级限流拒绝 |
| **4. 直连库保护规则** | 最长运行、最多返回行数、最多返回数据量（默认兜底：300 秒 / 100,000 行 / 64 MiB）；**租户规则优先于全局规则** | 查询安全红线 → 直连库保护规则 | 仅平台管理员 | DB Proxy 在超过时长/行数/字节数上限时中断查询 |

> **超卖说明（承诺配额 vs 物理容量）**  
> 平台允许各租户并发配额之和（`Σ 租户配额`）大于底层物理引擎容量，以支持错峰复用。以典型演示环境为例：概览中各租户承诺总配额可能高达 **Trino 233 / Spark 92**，而底层物理上限仅为 **Trino Engine 保护上限 16**、**Spark Engine `pool-a` 8**。当多租户同时打满时，底层保护上限 / Spark Engine 并发上限将作为最终物理护栏拦截或排队。

---

<a id="6-在线入口流程"></a>
## 6. 高级扩展：在线入口流程（可选）

<details>
<summary>展开查看独立在线只读入口模式（uqp-gateway-serving，默认收口于控制台高级选项）</summary>

在线入口由可选独立部署的在线网关 `uqp-gateway-serving` 承接，设计目标是**极低延迟、无配置库与 Redis 故障面**：

1. **配置来源**：在线网关不连 PostgreSQL、不连 Redis，约每 **30 秒**从 Console 内部接口 `GET /internal/v1/serving/snapshot` 拉取只读快照并在本地缓存（含 `uqp_tenant_gateway` 独占在线网关映射，Console 短暂不可用时继续使用最近有效快照）。
2. **准入校验顺序**（[ServingAdmission.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/ServingAdmission.java)）：
   - 校验客户端来源 IP 命中「入口允许网段（高级选项 → 在线入口）」。
   - 校验服务账号 JWT，且账号负载类型**必须为 `SERVING`（在线服务）**（非 `SERVING` 账号被拒 `403 WRONG_ENTRY`）。
   - 校验独占在线网关双向门禁：独占实例（注入 `uqp.owner-tenant`）拒绝非归属租户（`403 TENANT_GATEWAY_MISMATCH`）；共享在线网关根据快照中的 `uqp_tenant_gateway` 拒绝已交付独占在线网关的租户，并在错误信息中提示独占入口地址（`403 USE_DEDICATED_GATEWAY`）。
   - 校验数据源已开放在线入口，且在「在线服务数据源授权」（`uqp_serving_grant`）白名单内（否则 `403 DATASOURCE_DENIED`）。
   - 执行词法只读硬拦截（Trino 数据源额外执行 SQL 语法只读校验），拦截写操作（`400 READ_ONLY_MODE`）。
3. **限额与转发**：
   - **不走资源组、无租户配额、无 Redis 占位与 1d/7d 用量计量**。
   - **仅读取全局（`tenant='*'`）的直连库保护规则**（若快照中未配规则则兜底 `60` 秒超时），不读取按租户配置的直连库保护规则。
   - Trino 数据源转发至 `trinoClusterServing` 指定的 Trino Engine（携带 `uqp.wl=SERVING` 标签进入 Trino Engine 保护上限的 `serving` 层）；直连数据库转发至数据源绑定的在线入口 **DB Proxy**（`adapterGroupServing`）。

</details>

---

## 7. 提额与审批

### 7.1 四类审批申请处理行为

对照 [ApprovalHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ApprovalHandler.java)（L330–415）：

| 申请类型（`kind`） | 中文名称 | 批准后控制台是否自动生效 | 批准后状态与后续动作 |
| --- | --- | --- | --- |
| `TENANT_QUOTA` | 租户配额调整 | **自动生效** | 自动更新租户 Trino/Spark 配额、VIP 等级与默认资源组并发上限 → 状态变为 `APPROVED`（已生效） |
| `TENANT_EXTRA_CONCURRENCY` | 临时额外并发 | **自动生效** | 自动签发租户级临时额外并发记录（`uqp_quota_override`）→ 状态变为 `APPROVED`（已生效） |
| `RESOURCE_ISOLATION` | 隔离等级调整 | **仅更新策略标签** | 更新 `uqp_tenant.isolation_json`；目标为 `DEDICATED` 时进入 `DELIVERY_PENDING`（已批准·待交付），由运维通过 Helm / GitOps 交付独占资源后在控制台标记已交付（当维度为 `gatewayAnalytic` / `gatewayServing` 时，确认交付须填写 `endpointUrl` 及可选 `gatewayName`，同步写入 `uqp_tenant_gateway` 启用独占网关双向门禁）；否则直接 `APPROVED` |
| `RESOURCE_SCALE` | 资源池扩容 | **仅已登记 Spark Engine 自动改上限** | 若 `engine=SPARK` 且该 Spark Engine 已登记，自动更新 `uqp_spark_pool.max_concurrency` 并 `APPROVED`；其余情况（未登记 Spark Engine、Trino Engine、DB Proxy 等）进入 `DELIVERY_PENDING`，由运维按 Helm / GitOps 扩缩后确认交付（Console 保持零 K8s RBAC 边界） |

### 7.2 三种提额方式对比

| 方式 | 发起人 | 是否需要审批 | 作用范围 | 生效位置 |
| --- | --- | --- | --- | --- |
| **临时提额** | 平台管理员 / 租户管理员 | **不需要**（直接生效；租户管理员**仅可对自定义资源组**操作，修改默认资源组会返回 `403 DEFAULT_RG_PROTECTED`，且不可突破租户配额与默认组上限） | 单个资源组（或组内单个账号）的并发 / 用量上限 | 租户管理 / 我的资源 → 临时提额 |
| **临时额外并发** | 租户管理员发起（平台管理员亦可直接签发） | **需要平台管理员审批** | 整个租户的 Trino 或 Spark 并发配额（可全租户共享或指定单账号，带有效时长） | 我的资源发起 → 审批与变更批准 |
| **租户配额调整** | 租户管理员发起（平台管理员亦可直接编辑租户） | **需要平台管理员审批** | 长期修改租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限 | 我的资源发起 → 审批与变更批准 |

---

## 8. 角色与权限矩阵

可见页面严格对照 [nav.ts](../uqp-platform/uqp-console/web/src/lib/nav.ts)（`PLATFORM_PAGES` / `TENANT_PAGES` / `PLATFORM_NAV` / `TENANT_NAV`），编辑权限对照后端 Handler 校验：

| 能力 / 页面 | 平台管理员 | 租户管理员 |
| --- | --- | --- |
| **概览**（`#/overview`） | 全平台汇总、租户一览、资源组实时水位 | 仅所管租户配额、水位与待办 |
| **租户管理**（`#/tenants`） | 全部租户增删改、配额、归属成员、租户管理员配置 | **不可访问**（重定向至概览） |
| **我的资源**（`#/my-resources`） | 可访问（通常使用租户管理） | 查看本租户配额/隔离/默认资源组（只读）、管理自定义资源组、管理组内临时提额、发起审批申请 |
| **资源池管理**（`#/resources`） | 管理 Trino Engine + 保护上限、Spark Engine、登记/配置/删除 Spark Proxy 与 DB Proxy、全平台资源组 | **不可访问** |
| **默认资源组** | 可编辑、可切换默认资源组 | **只读**（不可修改配额，不可切换默认组，需发起配额申请） |
| **自定义资源组** | 全平台任意租户增删改与跨租户迁移 | 仅本租户增删改（不得超过租户各引擎配额、不得超过默认组用量/DB 上限，最多受子队列上限约束） |
| **路由与分组**（`#/trino-routing`） | 配置 Trino 路由策略（关闭/影子/灰度/全量）+ 试算 + 全平台分组规则 | 只读查看 Trino 路由策略，管理**本租户**的分组规则与试算 |
| **数据源管理**（`#/datasources`） | 数据源目录、入口 Proxy 绑定、租户授权与直连库加密凭据托管（Spark 连接由 Spark Proxy 配置管理） | **不可访问** |
| **账号管理**（`#/accounts`） | 全部服务账号、签发/吊销 Token、在线服务数据源授权、HR 归属查询、**按人吊销** | 仅本租户服务账号与 Token、本租户成员 HR 归属查询；**不可**配在线服务数据源授权与按人吊销 |
| **查询安全红线**（`#/query-guards`） | 配置全局/租户单查询最长运行上限与直连库保护规则 | **不可访问**（强校验 `PLATFORM_ADMIN`） |
| **用量审计**（`#/usage`） | 查看全平台实时并发与 1d/7d 用量、用量清零、**强制释放并发** | 仅看本租户用量与本租户用量清零；**不可**强制释放并发、不可看 Spark Engine 全池在跑数 |
| **审批与变更**（`#/changes`） | 审批全部申请、确认交付、查看并回滚全平台变更记录 | 查看本租户审批单与变更记录（不可自审、不可回滚平台级对象） |
| **系统运维**（`#/system`） | 查看运行状态与管理入口允许网段（分析/在线） | **不可访问** |

---

## 9. 已生效 vs 仅声明（诚实现状）

以下逐项如实列出当前版本中**真正生效的运行态机制**与**仅在控制台/数据库中声明、网关尚未强制执行**的配置项，附代码依据：

| 配置项 | 当前状态 | 真实运行态机制与代码依据 |
| --- | --- | --- |
| **独占网关（分析 / 在线，`uqp_tenant_gateway` + `uqp.owner-tenant` + Helm `dedicatedGateways`）** | **已生效** | 完整闭环生效：隔离声明 / 审批 → 运维按 Helm `dedicatedGateways` 人工部署独立网关并注入 `uqp.owner-tenant` → 控制台确认交付（`POST /api/v1/approvals/{id}/deliver`）或直接登记入口地址（`PUT /api/v1/tenants/{id}/gateways/{mode}`）至 `uqp_tenant_gateway` → 独占网关拒绝非本租户（`403 TENANT_GATEWAY_MISMATCH`），共享网关拒绝已交付租户并提示独占入口地址（`403 USE_DEDICATED_GATEWAY`），同时覆盖分析入口与在线入口 |
| **租户允许清单**（Trino 路由组 / Spark Engine） | **已生效** | Console 在保存资源组时强校验（[ResourceGroupHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ResourceGroupHandler.java) L300/306）；分析网关加载并强校验 `uqp_tenant_allow`（[UqpAnalyticConfigStore.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/config/UqpAnalyticConfigStore.java) L680–704、[UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) L754–774）；Trino 动态路由护栏拦截不在允许清单内的候选路由组（[TrinoRoutingPolicyAdapter.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java)） |
| **独占 Proxy 组隔离**（DB Proxy / Spark Proxy 的 `owner_tenant`） | **仅分析入口生效；在线入口未校验** | 分析网关强校验 `adapterGroup.ownerTenant()`，非归属租户直接拒绝 `403 ADAPTER_POOL_FORBIDDEN`（[UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) L782–786）；Console 内部凭据接口校验独占池专属 token（[InternalHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/InternalHandler.java) L242–252）。**注意**：在线网关快照 [ServingSnapshot.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ServingSnapshot.java) L69–72 未导出 `owner_tenant`，[ServingAdmission.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/ServingAdmission.java) 仅靠「在线服务数据源授权」白名单控制访问 |
| **数据源租户访问授权**（`uqp_datasource_tenant_grant` / `authorizedTenants`） | **仅限制独占 DB Proxy 拉取凭据，不拦截查询运行时** | 仅在独占 DB Proxy 使用池专属 token 调 Console `InternalHandler` 拉取凭据时校验（`403 POOL_DATASOURCE_DENIED`）；共享 DB Proxy、Trino 与 Spark（由 Spark Proxy 部署配置直接管理连接，不从 Console 拉取凭据）均不读取 `uqp_datasource_tenant_grant`，分析网关与在线网关亦未在查询路径检查此表 |
| **隔离策略 6 维开关**（`uqp_tenant.isolation_json`：`gatewayAnalytic`、`gatewayServing`、`dbAnalytic`、`dbServing`、`spark`、`trino`） | **仅声明（网关不直接读取）** | 分析网关与在线网关均不直接读取 `isolation_json`。控制台隔离表单已收口为「共享 / 独占」两档（不再暴露无运行态语义的 `VIP 弹性` / `VIP_ELASTIC`，后端仅保留历史数据兼容）；未自动拆分的独占标签仅作为治理声明与审批触发依据，不直接触发自动调度；独占网关与独占 Proxy 组分别通过 `uqp_tenant_gateway`（配合 `uqp.owner-tenant`）和 `owner_tenant` 实际生效，计算池白名单通过「允许清单」（`uqp_tenant_allow`）生效 |
| **VIP 等级**（`uqp_tenant.vip_tier`：`NONE` / `P0` / `P1` / `P2`） | **仅透传标签（本平台无内置优先保障）** | 网关仅将其作为客户端标签 `uqp.vip=<tier>` 透传给 Trino（[UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) L800–807）以及请求头 `X-Uqp-Vip-Tier` 发给外部动态路由服务（[TrinoRoutingPolicyAdapter.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java) L869–870）。Trino Engine 保护上限的选择器仅按 `uqp.wl` 分组（[TrinoBackstop.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstop.java) L46–55），且 [TrinoBackstopWriter.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstopWriter.java) 同步时会清理同 `environment` 下非 UQP 托管的其他 Trino 原生资源组，因此仅当自建外部动态路由服务消费 `X-Uqp-Vip-Tier` 时生效 |
| **`trusted` 受信 Token 免网段校验**（`uqp_sa_token.level='trusted'`） | **仅分析入口生效；在线入口未生效** | 分析网关校验 `level='trusted'` 并记录 `TRUSTED_ACCESS` 审计；但在线网关快照未导出 `trusted` 列表（[ServingSnapshot.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ServingSnapshot.java) L64–68），[UqpAuthService.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java) L446 在线入口固定按 `standard` 处理，仍受在线入口允许网段约束 |
| **Trino 路由策略热切换 `OFF` 与灰度算法** | **存在已知边界** | 当网关静态配置非 `OFF` 时，数据库热更 `mode=OFF` 存在未覆盖静态配置的已知缺陷（[TrinoRoutingPolicyAdapter.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java) L367）；`CANARY` 当前按随机百分比而非稳定哈希切流 |
| **资源组按引擎并发**（`trino` / `spark` / `db`） | **已生效（V8 起）** | Console 校验 + 分析网关 `RedisQuotaManager` 按 `uqp:conc:rg_z:{rg}:<engine>` 独立限流 + `uqp-usage-meter` `UsageStore` 按引擎释放 |
| **租户级单查询最长运行与直连库保护规则** | **已生效（V7 起）** | Console 托管于 `uqp_tenant_query_ceiling` 与 `uqp_guard_rule`（含 `tenant` 列），分析网关按 `min(资源组, 租户覆盖, 全局默认)` 与租户优先规则下发；在线入口固定仅用全局规则 |

---

## 10. 控制台页面 ↔ 概念映射

按平台管理员侧边栏结构梳理每个页面与标签页所配置的概念：

| 侧边栏分组 | 页面与标签页 | 配置 / 查看的核心概念 |
| --- | --- | --- |
| — | **概览**（`#/overview`） | 业务租户概览、全平台实时并发与承诺配额、待办审批、资源组实时水位 |
| **计算与资源** | **租户管理**（`#/tenants` → 配额与资源组 / 资源与隔离 / 成员与归属） | 租户配额、默认/自定义资源组、临时提额、允许清单、独占网关入口登记/解绑、独占 Proxy 绑定、隔离策略声明、租户管理员与部门/个人归属 |
| **计算与资源** | **资源池管理**（`#/resources`） | 5 个页签：**资源池总览**（四类池统一台账与租户/数据源映射）、**Trino Engine**（Trino 路由组、Trino Engine 登记与 Trino Engine 保护上限）、**Spark Engine**（Spark Engine 并发上限、连通探测、Spark Proxy 登记/配置/删除与单实例并发上限）、**DB Proxy**（DB Proxy 登记/配置/删除与单实例并发上限）、**全平台资源组**（全平台资源组增删改、显式租户筛选与搜索） |
| **计算与资源** | **路由与分组**（`#/trino-routing`） | Trino 路由策略（关闭/影子对比/灰度切流/全量启用）、路由对比试算、**分组规则**与分组规则试算 |
| **数据与身份** | **数据源管理**（`#/datasources`） | 数据源目录（`cid`）、引擎、catalog、分析/在线入口目标绑定、租户访问授权、直连库双用途加密连接凭据（Spark 连接由 Spark Proxy 部署配置管理） |
| **数据与身份** | **账号管理**（`#/accounts`） | 3 个页签：**服务账号**（增删改、签发/吊销 Token、在线服务数据源授权）、**个人账号 / HR 归属**（实时查 HR 与归属租户）、**按人吊销**（个人 Token 吊销时间点） |
| **治理与运维** | **查询安全红线**（`#/query-guards`） | 单查询最长运行上限（全局默认 + 租户覆盖）、直连库保护规则（全局 + 租户覆盖） |
| **治理与运维** | **用量审计**（`#/usage` → 用量 / 操作记录） | 资源组按引擎实时并发、今日 / 近 7 天 Trino CPU 与 Spark 占池时长、租户配额与 Spark Engine 水位、用量清零、强制释放并发、导出 CSV |
| **治理与运维** | **审批与变更**（`#/changes` → 审批管理 / 变更记录） | 4 类审批单审批与交付确认、全平台审计 Diff 与变更回滚 |
| **治理与运维** | **系统运维**（`#/system` → 运行状态 / 入口允许网段） | 配置重载周期/时区/Helm 运维提示、分析入口与在线入口允许网段（CIDR） |
| **帮助** | **平台模型说明**（`#/guide`） | 概念、查询链路、分层限额、提额与审批、角色权限矩阵、已生效 vs 仅声明现状及可搜索术语速查（所有 `?` 提示气泡可深链直达对应章节） |

> **已知信息架构注意点**  
> 1. **分组规则**位于「路由与分组」页下方，覆盖分析入口的 **Trino、Spark 与直连 DB** 三类查询；同页的「Trino 路由策略」仅作用于 Trino 查询的动态路由。  
> 2. 控制台里存在三个易混淆的“路由”概念：**Trino 路由组**（引擎分组标识）、**Trino 路由策略**（外部动态路由灰度开关）、**分组规则**（查询到资源组的映射规则），互不相同。

---

## 11. 旧称对照表

下列旧称已在标准词汇中废弃，除本对照表外不得在文档、控制台 UI 与对外说明中继续使用：

| 已废弃旧称 | 标准名称 | 说明 |
| --- | --- | --- |
| 网站入口 | **在线入口** | 流量入口概念，由在线网关承接 |
| 网站网关 / 网站服务组 | **在线网关**（`uqp-gateway-serving`） | 承接在线入口的网关组件 |
| 网站池 | **在线入口 DB Proxy** | 承接在线入口直连数据库查询的 DB Proxy |
| 转发组 / Trino 转发组 | **Trino 路由组** | `routing_group` / `trino_group` |
| Spark 池 | **Spark Engine** | `uqp_spark_pool` |
| Trino 集群 | **Trino Engine** | `gateway_backend` 单条记录 |
| Trino 集群兜底 | **Trino Engine 保护上限** | 底层由 Trino 原生资源组实现，避免简称为“资源组” |
| 查询代理池 / Adapter 组 | **Proxy 组**（细分 **Spark Proxy** / **DB Proxy**） | `uqp_adapter_group` |
| 直连代理 / DB Adapter | **DB Proxy** | `uqp_adapter_group`（`kind=DB`，进程 `uqp-db-adapter`） |

---

## 附录：实现出处索引

| 概念 / 机制 | 核心源码位置 | 数据表 / Redis 键 |
| --- | --- | --- |
| 定租户 | [TenantResolver.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TenantResolver.java)、[UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) | `uqp_tenant`、`uqp_tenant_member`、`uqp_service_account` |
| 定资源组与临时提额 | [ResourceGroupMatcher.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/policy/ResourceGroupMatcher.java)、[ResourceGroupHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ResourceGroupHandler.java) | `uqp_resource_group`（V1–V8）、`uqp_rg_rule`、`uqp_quota_override` |
| 按引擎并发占位与计量 | [RedisQuotaManager.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java)、[UsageStore.java](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java) | `uqp:conc:rg_z:{rg}:<engine>`、`uqp:conc:acct_z:{rg}:<engine>:<acct>`、`uqp:conc:tenant_z:{tenant}:<engine>`、`uqp:conc:pool_z:{pool}`、`uqp:usage:rg:{rg}:<meter>:<day>` |
| Trino 路由策略护栏 | [TrinoRoutingPolicyAdapter.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/routing/TrinoRoutingPolicyAdapter.java)、[TrinoRoutingHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/TrinoRoutingHandler.java) | `uqp_trino_routing_policy`、`uqp_tenant_allow`、`gateway_backend` |
| Trino Engine 保护上限 | [TrinoBackstop.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstop.java)、[TrinoBackstopWriter.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstopWriter.java) | `uqp_trino_backstop`、Trino 原生资源组库 |
| 查询安全红线 | [ProtectionHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ProtectionHandler.java)、[UqpProxyInterceptor.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) | `uqp_query_ceiling`、`uqp_tenant_query_ceiling`、`uqp_guard_rule`、`uqp_adapter_cap` |
| 在线入口快照与准入 | [ServingSnapshot.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ServingSnapshot.java)、[ServingAdmission.java](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/serving/ServingAdmission.java) | `uqp_serving_grant`、`uqp_allowed_network`、`uqp_datasource`、`uqp_guard_rule`（`tenant='*'`） |
| 审批流与交付跟踪 | [ApprovalHandler.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ApprovalHandler.java) | `uqp_approval_request`（V5–V6） |
| 控制台导航与权限边界 | [nav.ts](../uqp-platform/uqp-console/web/src/lib/nav.ts)、[AccessGuard.java](../uqp-platform/uqp-console/src/main/java/io/uqp/console/auth/AccessGuard.java) | 控制台 React 19 + TypeScript + Vite 7（`uqp-console/web/`） |
