# UQP 平台设计：架构、核心概念与权限体系

<a id="architecture-overview"></a>

## 1. 整体架构与数据流

UQP 采用 **双平面隔离（分析核心 + 湖仓工作台）** 与 **All-in-Trino + Spark Connect / Airflow 场景解耦** 架构：

```mermaid
flowchart LR
  User["业务人员 / 分析师"] --> WS["Workspace 湖仓工作台"]
  User --> Agent["AI 智能体"] --> CLI["bd-cli"]
  CLI -->|保存 / 读取查询资产| WS
  CLI -->|交互式 Trino SQL| GW["uqp-gateway 分析网关"]
  WS -->|交互式 Trino SQL| GW
  GW --> TR["Trino 集群"] --> Cat["Catalog（Iceberg / Hive / MySQL 等）"]
  Eng["数据工程师"] --> WS
  WS -->|交互式 Spark ETL| SC["Spark Connect"]
  WS -->|JupyterLab 实例| JP["JupyterLab"]
  WS -.->|可选 Git 适配器，按作业生成 Python DAG| Git["企业 Git 合并请求"]
  Git -.->|审核后合入受保护分支，按 bundle 加载| AF["企业共享 Airflow"]
  WS -->|手动触发与运行状态| AF
  AF -->|批处理 DAG| K8S["Kubernetes 原生 Spark"]
  Ops["平台 / 租户管理员"] --> CON["uqp-console 治理台"]
  CON -.->|租户 / 身份 / 配额| WS
  CON -.->|资源组 / 路由配置| GW
  GW -.-> AUTH["企业身份与权限中心"]
  WS -.->|同源表授权| AUTH
  TR -->|完成事件| K["Kafka"] --> Meter["uqp-usage-meter"] --> RD["Redis Sentinel"]
  GW <-->|并发占位 / 配额| RD
```

| 场景 | 执行通道 | 权限与隔离边界 |
| --- | --- | --- |
| **交互式 SQL 分析** | `Workspace` / `bd-cli` / BI → `uqp-gateway` → Trino 集群（外部库统一挂载为 Trino Catalog） | 分析网关仅执行 Trino ANSI SQL（非 Trino 返回 `TRINO_ONLY`）；按当前账号解析 AST 校验表级 `READ`/`WRITE`，匹配租户与资源组，经 Redis 控制并发与 1d/7d 用量 |
| **交互式数据开发** | `Workspace` 直连 Spark Connect / JupyterLab | 与分析网关共享同一字节码 [TableAuthorizer](../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)，同一物理表在两端使用相同企业权限标识；Workspace 独立控制 Spark 并发 |
| **批量作业调度** | Workspace → 可选企业 Git 审核 → 共享 Airflow → Kubernetes 原生弹性 Spark / Trino | 提交新版本时按申请人逐节点校验源表 `READ` 与目标表 `WRITE`。生产版本归租户，以服务主体执行。排队、定时触发与技术重试不回查个人表权限 |

### 关键组件与源码索引

| 组件 | 部署单元 | 核心职责与源码 |
| --- | --- | --- |
| `gateway-ha` + `uqp-gateway-plugin` | [分析核心 Chart](../uqp-platform/deploy/k8s-production/chart) | 认证、表授权（[UqpProxyInterceptor](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)、[UqpAuthorizationResource](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpAuthorizationResource.java)）、租户/资源组匹配、Trino 路由与 Redis 占位 |
| `uqp-console` | [分析核心 Chart](../uqp-platform/deploy/k8s-production/chart) | 租户、资源组、数据源、服务账号、审批、Trino 原生资源组同步与审计（[uqp-console](../uqp-platform/uqp-console)） |
| `uqp-usage-meter` | [分析核心 Chart](../uqp-platform/deploy/k8s-production/chart) | 消费 Kafka `uqp-audit-trino` 完成事件，释放并发占位并幂等累计 1d/7d CPU 用量（[uqp-usage-meter](../uqp-platform/uqp-usage-meter)） |
| `uqp-workspace` | [工作台 Chart](../uqp-platform/deploy/k8s-workspace-production/chart) | 独立库（`uqp_workspace`）与独立 Redis DB，承载湖仓分析资产、Spark Connect 直连、Airflow/Jupyter 集成（[TrinoStatementBridge](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/gateway/TrinoStatementBridge.java)、[EngineeringService](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/EngineeringService.java)） |
| [uqp-workspace/web](../uqp-platform/uqp-workspace/web) | `uqp-workspace` 的 `/` | SQL 编辑器（Monaco）、分析资产、数据开发和数据审批，调用同源 `/ws/api/v1/` |
| [uqp-console/web](../uqp-platform/uqp-console/web) | `uqp-console` 的 `/ui/` | 租户、资源和平台变更管理，调用同源 `/api/v1/`，不依赖 Monaco |
| `uqp-authorization` / `bd-cli` | 共享库 / CLI | 企业表授权公共库（[uqp-authorization](../uqp-platform/uqp-authorization)）与基于 Trino CLI 484 的分析命令行（[bd-cli](../uqp-platform/bd-cli)） |

### 前端与登录边界

Workspace 和 Console 分别维护路由、业务页面、API 客户端、状态与登录流程，独立[安装、测试并打包](development.md#web-apps)。两端只通过 [`@uqp/ui`](../uqp-platform/uqp-ui/src/index.ts) 复用按钮、加载指示器、登录表单和样式。登录表单把操作交给应用提供的回调，组件库不调用业务接口，也不保存会话。

配置有效的 `UQP_CONSOLE_PUBLIC_URL` 后，平台管理员和当前租户的管理员可以通过工作台的[管理控制台链接](../uqp-platform/uqp-workspace/web/src/layout/ConsoleLink.tsx)在新标签页打开 Console。链接不携带登录凭据。两端可以接入同一企业身份提供方，各自签发和校验登录 Cookie。Console 独立检查管理权限。

Workspace 默认关闭对 Console 管理 API 的代理（`UQP_CONSOLE_PROXY_ENABLED=false`）。工作台后端仍通过 `UQP_CONSOLE_URL` 调用 Console 内部接口获取身份和租户信息。浏览器只需要能访问公开入口。

---

<a id="product-scope"></a>

## 2. 术语表与核心概念

共享查询、仪表板、笔记本或问数空间**只共享定义，不共享作者执行结果**；查看者点击运行/刷新时始终按本人身份校验企业表权限与本人租户配额。

| 标准名称 | 代码 / 表字段 | 定义 | 配置位置 | 维护者 |
| --- | --- | --- | --- | --- |
| **分析入口 / 分析网关** | `entry=analytic` / `uqp-gateway` | 统一执行 Trino SQL 的认证、表授权、限流与路由入口 | 系统运维 → 入口允许网段 | 平台管理员 |
| **独占网关** | `uqp_tenant_gateway` / `uqp.owner-tenant` | 按需为特定租户独立部署的分析网关（新部门默认共享） | 租户管理 & Helm | 平台管理员 / 运维 |
| **工作台** | `uqp-workspace` | 独立部署的租户内分析资产、Spark ETL、作业与日志平台 | Workspace | 按资产与动作授权 |
| **租户 / 公共租户** | `uqp_tenant`（`public`） | 业务线治理主体，含引擎配额、允许清单与成员；未映射人员落入 `public` | 租户管理 | 平台管理员 |
| **租户归属** | `uqp_tenant_member`（`PERSON` / `DEPT`） | 个人精确映射优先，其次沿 `deptPath` 由最深部门向上匹配（自动覆盖下级） | 租户管理 → 成员与归属 | 平台管理员 |
| **Trino Engine / 路由组** | `gateway_backend` / `routing_group` | 单个 Trino 集群实例及其逻辑路由分组标识 | 资源池管理 → Trino Engine | 平台管理员 |
| **Trino 路由策略** | `uqp_trino_routing_policy` | 动态路由控制模式：`OFF` / `SHADOW` / `CANARY` / `ACTIVE` | 路由与分组 → 路由策略 | 平台管理员 |
| **Trino Engine 保护上限** | `uqp_trino_backstop` | 写入单 Trino 集群 `trino_rg` 的原生资源组兜底树（`global/analytic/serving/other`） | 资源池管理 → Trino Engine | 平台管理员 |
| **Spark Engine** | `uqp_spark_pool` | Spark Connect 资源池登记项及总并发上限 | 资源池管理 → Spark Engine | 平台管理员 |
| **允许清单** | `uqp_tenant_allow` | 租户允许使用的 Trino 路由组与 Spark 资源白名单 | 租户管理 → 资源与隔离 | 平台管理员 |
| **资源组（默认 / 自定义）** | `uqp_resource_group`（`is_default`） | 租户内按场景划分的并发、1d/7d 用量与单查询上限策略 | 资源池管理 / 我的资源 | 平台 / 租户管理员（限自定义组） |
| **分组规则** | `uqp_rg_rule` | 按 `priority` 升序匹配租户内资源组（跨维度 AND、同维度 OR、东八区时段） | 路由与分组 | 平台 / 租户管理员 |
| **查询安全红线** | `uqp_query_ceiling` / `uqp_tenant_query_ceiling` | 全局与租户级单查询最长运行时长上限 | 查询安全红线 | 平台管理员 |
| **临时提额 / 额外并发** | `uqp_quota_override` | 有时效的资源组/单账号上限覆盖，或经审批签发的租户级额外并发 | 我的资源 / 审批与变更 | 平台 / 租户管理员 |
| **企业数据角色** | `dataRoles` | 企业权限中心授予的表读写角色；可用于资源组规则匹配，但不反推表权 | 企业权限中心 | 企业数据权限负责人 |
| **服务账号与 Token** | `uqp_service_account` / `uqp_sa_token` | 绑定租户与负载的非个人账号；`standard` 常规、`trusted` 短期（≤ 7 天） | 账号管理 | 平台 / 租户管理员 |
| **按人吊销** | `uqp_person_revocation` | 设定个人凭据吊销时间点，早于该时刻签发的 Token 与会话立即失效 | 账号管理 → 按人吊销 | 平台管理员 |
| **占位 / 用量清零 / 强制释放** | Redis `uqp:slot:*` / `uqp:usage:*` | 网关自动维护的运行中并发槽位与 1d/7d 累计用量 | 用量审计 | 平台 / 租户管理员（强释仅平台） |

### 2.1 定租户、定资源组与分层限额

1. **定租户**：服务账号直接取 `uqp_service_account.tenant`；个人账号先查 `PERSON` 精确映射，再沿 HR `deptPath` 由最深部门向上查 `DEPT`，未命中落入 `public`（HR 服务异常且 5 分钟本地缓存过期时，Console 对个人账号身份解析 fail-closed 返回 `503 HR_UNAVAILABLE`，不误落 `public`；分析网关优先复用 1 小时内末次快照）。
2. **定资源组**：仅匹配当前租户规则，按 `(priority, id)` 升序首条命中；6 个维度（`accounts`、`workloads`、`dataSources`、`dataRoles`、`depts`、`timeWindows` 东八区支持跨午夜）跨维度 AND、同维度 OR。未命中落入 `is_default=1` 默认组（缺默认组返回 `503 RESOURCE_GROUP_NOT_CONFIGURED`），再按 `id` 升序叠加未过期的 `uqp_quota_override`。

| 限额层级 | 限额对象 | 超限表现 |
| --- | --- | --- |
| 1. 资源组并发（按引擎独立，V8） | `trinoMaxConcurrency` / `trinoMaxConcurrencyPerAccount` | 网关 `429`（`Retry-After: 5`）：`CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` |
| 2. 资源组累计用量 | 1d / 7d Trino CPU 时长（组级 & 账号级） | 网关 `429`：`CPU_1D` / `CPU_7D` / `ACCOUNT_CPU_1D` / `ACCOUNT_CPU_7D` |
| 3. 租户配额 | 租户 Trino 总并发 + 有效临时额外并发 | 网关 `429`（`Retry-After: 5`）：`TENANT_QUOTA_FULL` |
| 4. Trino Engine 保护上限 | 单 Trino 集群原生资源组（并发、排队、内存） | Trino 内部排队；超排队上限由 Trino 拒单 |
| 5. 单查询上限 | 租户/全局安全红线与资源组单查询上限取较小值 | Trino 执行超阈终止 |
| **Workspace 直连 Spark** | `min(租户 Spark 配额, 工作台并发上限)`，基于 Redis 槽位 | 满载返回 `SPARK_ETL_CONCURRENCY_FULL`（与 Airflow 原生 K8s Spark 独立） |

### 2.2 四类审批流与 Console 管理员矩阵

| 审批类型（`kind`） | 批准后行为 | 说明 |
| --- | --- | --- |
| `TENANT_QUOTA` / `TENANT_EXTRA_CONCURRENCY` | **自动生效**（`APPROVED`） | 分别长期调整租户配额/VIP/默认组，或签发有时效的租户级共享/单账号额外并发 |
| `RESOURCE_ISOLATION` / `RESOURCE_SCALE` | 需外部交付时进入 `DELIVERY_PENDING` | 隔离切 `DEDICATED` 须运维 Helm 交付后确认（切回 `SHARED` 直接生效）；扩容未登记池/Trino 须交付确认（调整已登记 `uqp_spark_pool` 并发直接生效） |

> 租户管理员可直接对本租户**自定义资源组**免审批临时提额（不得突破租户配额与默认组上限；默认组受 `403 DEFAULT_RG_PROTECTED` 保护）。

| Console 页面 / 能力 | 平台管理员 | 租户管理员 |
| --- | --- | --- |
| 概览 / 审批与变更 | 全平台汇总；审批、确认交付与变更回滚 | 仅所管租户；查看与撤回待审申请、回滚本租户可编辑对象的变更 |
| 租户管理 / 资源池管理 / 查询安全红线 / 系统运维 | 全部增删改与运维配置 | **不可访问（403）** |
| 我的资源 | 可访问 | 查看只读租户配额、管理自定义资源组与临时提额、发起审批（不含 `public`） |
| 路由与分组 / 数据源 / 账号管理 | 全平台规则、Trino 路由策略、数据源与按人吊销 | 只读路由策略与获准数据源；管理本租户规则/试算、服务账号与普通 Token |
| 用量审计 | 全平台查看、清零与**强制释放并发** | 仅本租户查看与清零（不可强制释放） |

---

<a id="permissions"></a>

## 3. 三层权限体系与表级读写授权

### 3.1 权限分离原则与企业表级授权（Trino & Spark 共用）

1. **租户与管理边界**：服务端可信会话解析身份与租户；跨租户资源一律 `404`（不暴露存在性），同租户无权返回 `403`。管理角色、项目成员、作业编辑/运行权均**不自动授予**业务表读写权或他人执行结果/未授权日志访问权。
2. **只读优先**：AI 智能体、`bd-cli --agent` 与「只读运行」入口强制只读，即便本人持有目标表 `WRITE` 也拒绝写语句（`READ_ONLY_MODE`）。
3. **共享字节码表授权**：Trino 分析网关与 Workspace 直连 Spark Connect 打包**同一** [TableAuthorizer](../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java)，调用企业权限中心 `GET /accounts/{account}/data-roles` 与 `POST /table-grants`（进程内各缓存 60s；缺失、冲突或不可用均 fail-closed 返回 `TABLE_DENIED` / `AUTHZ_UNAVAILABLE`）。

| 场景 | 表级授权检查规则 |
| --- | --- |
| 查询 / 预览 / 统计（含 `SHOW STATS`） | 涉及的每张实际源表均须命中 `READ`；多表 JOIN 全部满足 |
| 写入 / CTAS / MERGE / DROP / TRUNCATE / Iceberg 演进 | 目标表须命中 `WRITE` 且入口允许写；支持 Trino/Spark 受控 Iceberg 列/分区/属性演进、维护（`optimize`/`expire_snapshots`/`rewrite_data_files`）、分支与快照回滚，严禁修改底层存储路径属性（`location`/`external_location`/`write.*.path`）；生产库 DDL 默认经审批门禁放行（沙箱前缀 `sandbox`/`tmp`/`temp`/`dev` 直通） |
| 历史结果轮询与 CSV/TSV/JSON 导出 | 仅原执行者本人可访问：执行提交时向 `/v1/statement` 携带 `X-Uqp-Expected-Fingerprint` 由网关核验；结果轮询与导出每次调 `POST /uqp/v1/authorize` 复验当前表权，并由 Workspace 本地比对 64 位指纹（变更则 `403 RESULT_SCOPE_CHANGED`） |
| Workspace 直连 Spark Connect | [SparkTableAccess](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/SparkTableAccess.java) 解析单条 SQL 区分源/目标表，拒绝未登记目录与动态路径，记录 `SPARK_AUTHZ` 审计 |
| **ETL 提交至企业 Airflow** | **表权限检查止于提交调度器**：试跑或提交新版本时逐节点校验全量源表 `READ` 与目标表 `WRITE`（失败记 `JOB_AUTHZ_DENIED` 且不调 Airflow）；受理后排队、定时触发与重试不再回查个人表权 |

- **表授权升级 / 回退顺序**：升级须**先全部共享及独占 Gateway**（验证 `plugin-libs/uqp-authorization-*.jar` 与 `POST /uqp/v1/authorize` 返回 200/403）**再 Workspace**（配 `authz.url` 与 `sparkConnect.catalogPermissions`）；回退须**先 Workspace 再 Gateway**。

### 3.2 Workspace 资产与作业 / 运行 / 日志 ACL（Flyway V4）

Workspace 按本次请求解析出的租户判断管理资格。[身份快照](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/ConsoleInternalClient.java)中平台管理员具备当前租户管理资格，租户管理员必须在 `adminTenants` 中命中当前租户。例如仅管理财务租户的用户进入销售租户，按普通成员处理。管理资格不自动授予表的 `READ` 或 `WRITE`，作业运行和日志还要分别核对作业授权。Workspace 与 `bd-cli` 共用这条规则。

组织架构查询失败或响应格式异常时，Console 只复用同一账号最近 5 分钟内成功获取的部门路径。没有可用记录时拒绝解析。此缓存不含管理员资格、个人吊销状态或表权限。Console 身份服务不可用或身份响应异常时，工作台请求返回 503，CLI 保存查询接口返回 502，客户端不会自行选择公共租户。

- **资产 ACL**：已保存查询、准备流（`prep_flow`）、实验（`experiment`）、模型（`model`）、推理端点（`serving_endpoint`）、仪表板、笔记本、告警、问数空间均校验租户归属与 ACL（通用资产空 ACL 默认策略见 §3.4 `G02`）；跨租户共享在已保存查询返 `403 CROSS_TENANT_SHARE_DENIED`、通用 V2 资产返 `400 INVALID_ACL`、作业返 `403 JOB_FORBIDDEN`；作业日志强制脱敏 Token/Cookie/密码/SQL，推理端点隐藏凭据头并对非本人调用记录屏蔽为 `[redacted]`。
- **作业与项目成员**：新建作业默认**仅创建者可见**；绑定项目后“全体”仅覆盖项目内本租户成员（项目名单与作业 ACL 取交集；移出项目成员自动清理其在该项目作业上的个人授权，重加不恢复）。`GET /jobs`、`GET /runs`、`GET /compute/overview` 均在数据库分页前过滤；项目成员与作业 ACL 支持 `revision` 乐观锁（冲突 `409`）。

| 作业授权组合（`/ws/api/v1/acl/job/{id}`） | 可见与可执行范围 |
| --- | --- |
| `VIEWER` | 作业摘要、运行状态、触发人、耗时；**不返回**任务 SQL、原始错误与日志 |
| `VIEWER` + `LOG` | 额外允许经 `GET /runs/{id}/airflow-logs` 查看**脱敏日志**（单段 ≤ 8,000 字，核对共享 DAG 的手动运行 ID 或由原审批版本推导出的定时 DAG 与运行 ID） |
| `EDITOR`（按需勾选 `RUN` / `LOG`） | 可编辑草稿（要求全部引用查询可读；若被撤权则隐藏旧 SQL，仅创建者可修复）；`RUN` 允许发起运行。个人试跑逐节点预检表权限，触发已发布的企业版本只使用核准快照 |
| 个人 `OWNER` | 含 `EDITOR` + `RUN` + `LOG` + 授权管理（禁止全租户 `OWNER`；项目改绑仅原始创建者） |

- **V4 升级与回退**：[V4 迁移](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V4__job_access.sql) 将空 ACL 收紧为仅创建者可见、禁用全租户 `OWNER`、既有编辑者保留 `RUN` 不自动授 `LOG`。升级前先停旧副本相关入口完成 V4 后再放量；不可直接用旧版本镜像直连 V4 库回退。

**作业运行与审批的职责划分**

- [JobTaskPreflight](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/JobTaskPreflight.java) 解析引用查询、逐节点校验表权限，供个人试跑与版本提审共用。审批服务不调用作业执行服务。
- [JobRunPolicy](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/governance/JobRunPolicy.java) 区分个人执行和租户发布。触发企业已发布版本仍须有作业运行权，并核对审批绑定、内容摘要和租户服务主体。核对失败会拒绝触发。Airflow 已受理的排队、定时执行与重试不依赖个人登录或个人表权限。
- [EngineeringStore](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/EngineeringStore.java) 在事务内先锁作业再更新运行记录。按启动时间和运行 ID 降序选出最新一次运行，只有它可以更新作业摘要。旧运行迟到时只更新自己的历史记录，终态不会被重复回调覆盖。外部调度请求不持有数据库锁。

### 3.3 Workspace 统一数据审批门禁、企业 OAuth2.0 主体台账与治理扩展（Flyway V5–V10）

遵循企业统一身份认证原则，工作台**不维护任何独立本地密码体系**，通过 [V5 迁移](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V5__principals_and_approvals.sql) 新增两张核心治理表，并在 [V6](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V6__git_etl_releases.sql) / [V7](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V7__quality_observations.sql) / [V8](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V8__job_repair.sql) / [V9](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V9__catalog_governance_and_job_enhancements.sql) / [V10](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V10__airflow_external_dags_and_backfills.sql) 依次扩展 Git 发布、作业质量回执（`ws_quality_observation`）、局部修复记录（`ws_job_repair`）、目录治理元数据、Airflow 3.4.1 Asset 积木编排，以及外部既有 Airflow DAG 单租户纳管与原生 `/api/v2/backfills` 补数台账：

1. **`ws_principal`（统一 OAuth2.0 账号主体台账）**：个人用户（`USER`）随企业 OAuth2.0 / OIDC 登录（解析 `id_token` + `/userinfo` + HR `deptPath`）自动同步 `iss`/`sub`/`email`；服务主体（`SERVICE_PRINCIPAL`）通过内部只读接口 `GET /internal/v1/workspace/service-accounts` 自动同步自 Console 权威表 `uqp_service_account`，支持管理员登记企业 OAuth2 `client_id`、离职一键交接责任人（`owner_principal_id`）及状态管控；`ws_audit_log` 同步落账 `principal_id`/`oauth_sub`/`approval_id`。
2. **`ws_approval`（四类数据操作统一审批门禁）**：Workspace 默认在[平台内置审批](contracts/README.md#built-in-approvals)中处理申请、审核、执行和审计（可选通过 `POST /ws/api/v1/approvals/oa-callback` 与企业 OA 双向签名联动）。使用规范化载荷摘要 `payload_sha256` 校验内容，支持职责分离（`enforceSoD` 禁自申自批）、有效期限（默认 24h）和原子一次性执行核销（`APPROVED → EXECUTING → EXECUTED`）。

| 审批类型（`kind`） | 触发条件与免批范围 | 批准与执行闭环 |
| --- | --- | --- |
| `TABLE_DDL` | 生产库 DDL / Iceberg 演进与回滚直接运行返 `403 DDL_APPROVAL_REQUIRED`；沙箱前缀（`sandbox`/`tmp`/`temp`/`dev`）直通 | 审批通过后在 `#/approvals` 一键凭票经 Trino/Spark 执行并写回审计 |
| `DATA_INGESTION` | 小文件入湖（CSV/TSV/JSONL ≤ 5,000 行，`CREATE`/`APPEND`/`OVERWRITE`）与批处理管道上线 | 小文件获批后执行真实 `CREATE`/`INSERT` 并记录写入行数；管道须绑定有效 `SERVICE_PRINCIPAL` 并核验载荷摘要后方可触发 |
| `DATA_EXPORT` | `GET /ws/api/v1/statements/{id}/download` 超过免批行数阈值（默认 1,000 行）返 `403 EXPORT_APPROVAL_REQUIRED` | 获批后凭一次性 `?approvalId=...` 核销下载并记录审计 |
| `ETL_RELEASE` | 默认在 Workspace 审批。启用 Git 发布后，作业运行入口只接受已发布版本 | 提审需要作业编辑权、运行权、表权限及同租户有效服务主体。Git 发布由指定审核人完成合并，工作台不能代批 |

### 3.4 当前 GA 能力边界（G01–G05）

| 编号 | 当前 GA 已落地 | 后续演进方向 |
| --- | --- | --- |
| `G01` | Workspace 角色 `member`/`tenant_admin`/`platform_admin`；Console HR 部门解析 fail-closed（`503` + 5m 缓存） | 租户内细分 B1（只读）/ B2（分析师）/ B3（工程师）角色上限 |
| `G02` | 补齐准备流/实验/模型/推理端点租户内 ACL；已保存查询与作业严格按 ACL 隔离 | 统一通用分析资产空 ACL 的默认可见策略 |
| `G03` | 创建者独占项目改绑与引用修复；Git 审核中或已发布作业禁止直接删除和改绑项目 | 分离原始创建者与当前负责人，已发布作业软归档 |
| `G04` | 乐观锁与 `RESOURCE_ACL_UPDATE` / `JOB_PROJECT_MEMBERS_UPDATE` 审计 | 审计补齐变更前后的完整成员差异清单 |
| `G05` | 手动预检、分页前过滤、独立 `LOG` 权限、日志脱敏与 Airflow 3.4.1 Asset 积木编排（参数化触发、Webhook 告警与自动对账） | 企业 Git 适配器现场联调与按需限定区间补数（`bd-cli` 专注只读查数与查询资产复用，作业编排归 Workspace Web，底层集群运维归平台侧 Airflow UI / `airflowctl`） |

---

<a id="gateway-extension-points"></a>
<a id="key-rotation"></a>

## 4. 网关扩展、Redis 计量、Airflow 路线与故障恢复

### 4.1 Trino Gateway 扩展点与 Redis / Kafka 契约

`uqp-gateway-plugin` 通过 [ProxyRequestInterceptor](../uqp-platform/trino-gateway/gateway-ha/src/main/java/io/trino/gateway/proxyserver/extension/ProxyRequestInterceptor.java) 与 Guice `OptionalBinder` 挂载至上游 `gateway-ha`：

- `beforeRoute`：身份认证、来源网段校验、SQL AST 分析、表授权、资源组匹配、Redis 占位与转发 JWT 签名。
- `onQuerySubmitted` / `onQuerySubmitFailed`：首响已终态则立即释放临时占位；否则将 `pendingId` 绑定为 `queryId` 并写审计。
- `onPaginationHeadPeek` / `onQueryHeartbeat` / `onQueryCanceled`：读取翻页响应前 4 KiB 判终态并每 55s 续租或释放占位；未知 `queryId` 返回 404 不回退默认组。

| Redis 键（Hash Tag 保单 Lua 单槽位） | TTL | 用途 |
| --- | --- | --- |
| `uqp:slot:p:{pendingId}` / `uqp:slot:q:{queryId}` | 60s / 360s | 临时 / 运行中占位记录（终态或取消即删） |
| `uqp:done:{queryId}` | 60s | 终态标记（防完成事件早于绑定导致漏释放） |
| `uqp:conc:rg_z:{rg}:<engine>` / `acct_z:{rg}:<engine>:<acct>` | 无 | 资源组与单账号在跑查询 ZSET（先清过期再 `ZCARD`） |
| `uqp:conc:tenant_z:{tenant}:<engine>` / `tenant_extra*_z` | 无 / 420s | 租户共享并发与专属额外并发 ZSET |
| `uqp:usage:rg:{rg}:<meter>:<yyyyMMdd>` / `acct:{rg}:<meter>:<yyyyMMdd>` | 9d | 自然日（`+08:00`）组级与账号级 CPU/Spark 用量（毫秒） |
| `uqp:metered:{rg}:<queryId>` | 完成日+9d | `uqp-usage-meter` 幂等计费去重键 |

- **Kafka 审计主题**：`uqp-audit-gateway`（网关 `SUBMITTED`/`REJECTED`/`TRUSTED_ACCESS`）、`uqp-audit-trino`（Trino 完成事件，保留 ≥ 7 天、单条 ≤ 5 MiB）。
- **Trino 原生兜底与密钥轮换**：Console 使用最小权限账号 `uqp_console_rg` 维护 `trino_rg` 的 `global -> analytic / serving / other` 树（按 `uqp.wl` 路由，每秒生效）。TLS 证书、RSA 转发/服务账号签名密钥与 AES 主密钥均支持多版本/双 `kid` 无中断轮换，步骤见 [生产部署手册](deploy.md#key-rotation)。

### 4.2 企业 Airflow 接入规范与分阶段路线

公司共享 Airflow 3.4.1，按租户和服务主体划分执行范围。Airflow 托管 DAG，负责计算触发时间、节点依赖、排队、超时与重试。Workspace 管理定义、权限、审批和运行台账。分发方式可选[托管快照](../uqp-platform/deploy/k8s-workspace-production/chart/README.md)或[企业 Git](deploy.md#git-airflow3)。同一部署只启用一种，手动触发不会恢复已暂停的 DAG。下列流程适用于企业 Git。

1. **提审**。Workspace 按租户提供仓库和目录范围。申请人选择范围、相对目录与服务主体。服务端校验作业编辑与运行权限、解析引用查询、检查表级读写，冻结 SQL、调度参数、执行身份和发布目标。审批详情只返回摘要。
2. **审核**。同一作业同时最多一张 `GIT_PENDING` 单。适配器提交独立分支并发起合并请求。单据从 `SUBMITTING` 进入 `REVIEWING`。结果不明时标记 `SUBMIT_FAILED`，只允许申请人在原单重试相同分支和内容。审核关闭后进入 `CLOSED`。申请人不能自审。
3. **生效**。合并确认后进入 `WAITING_AIRFLOW`。Workspace 核实 DAG、bundle 和版本摘要后标记 `PUBLISHED`，记录暂停状态。真正的调度由 Airflow 在加载受保护分支后启动，Git 必须在合并前强制执行审核规则。Workspace 的同步结果不能阻止已经合并的代码运行。
4. **运行**。编辑下一版草稿不影响线上版本。手动运行仍查作业运行权、租户归属、版本和服务主体。向 Airflow 3 的请求仅带审批 ID、版本摘要和运行 ID。个人表权限变更不影响已发布版本。运行结果不明时只查询原运行 ID。Git 模式下 Workspace 仅提供受作业权限控制的运行摘要，详细任务日志由企业 Airflow 控制。

| 阶段 | 状态 | 核心范围 |
| --- | --- | --- |
| 1. 保护共享 DAG 暂停态 | **已完成** | 触发路径零次 PATCH；禁止 `SYNC_LOCAL` 绕过已配置调度器 |
| 2. 作业/运行/日志统一授权 | **已完成** | 分页前过滤、项目成员校验、独立 `LOG` 权限与日志脱敏 |
| 3. 企业既有 DAG 纳管 | **已完成** | 自建 Airflow 3 既有 DAG 发现与单租户独占绑定（`AIRFLOW_EXTERNAL`），统一套用 Workspace ACL（查看/触发/补数/脱敏日志）、节点时间线与 Asset 血缘 |
| 4. 不可变版本与执行身份 | 本地验证通过 | 冻结提交版本和服务主体，自建 Airflow 3 推荐零 Sidecar [动态 DAG Factory](../integrations/airflow/uqp_dag_factory.py) + [Listener 秒级回推](../integrations/airflow/uqp_listener.py) |
| 5. 持久化台账与异步对账 | **已完成** | 托管/Factory 与 Git 模式均支持 `manual` / `scheduled__` / `asset_triggered__` / `backfill__` 对账、ETag 304 缓存刷新与 Listener 秒级事件推送（`HostedRunSync` 60s 兜底） |
| 6. 原生 K8s Spark 占额与取消 | 规划中 | 资源规格映射、写入幂等键、Driver/Executor 释放核验与账单对账 |
| 7. 原生区间补数（Backfill） | **已完成** | Workspace 网页端校验 `RUN` 权限、31 天上限与并发 ≤ 5，直调 Airflow 3 原生 `/api/v2/backfills`（支持 `none`/`failed`/`completed` 与暂停/恢复/取消）；`bd-cli` 专注只读查数 |

<a id="failure-matrix"></a>

### 4.3 核心依赖故障与恢复矩阵

| 故障场景 | 影响范围 | 恢复条件 |
| --- | --- | --- |
| **Console 不可用** | 暂停配置变更、审批与 Workspace 新登录；分析网关继续沿用内存快照提供查询 | 恢复 Console 副本并核对网关配置刷新 |
| **HR 目录接口不可用** | Console 在 5 分钟缓存过期后对个人账号身份解析 fail-closed 返回 `503 HR_UNAVAILABLE`，不误落 `public`；分析网关优先降级复用 1 小时内末次快照 | 恢复 HR 接口即自动恢复 |
| **Redis 主库不可用** | 需占位的查询在写入或 `WAIT 1` 失败时返回 `503`；Meter 暂停提交 Kafka 位点并重试 | Sentinel 选主且副本追平后自动接流；三份全丢按 [Redis 冷重建](deploy.md#redis-cold-rebuild) 处理 |
| **Kafka 不可用** | 发送失败记入 `uqp_audit_dropped_total`；恢复后消费幂等补计 | 核对分区位点，缺失记录按 [用量归档](deploy.md#usage-archive) 从独立收据补录 |
| **外部 Trino 路由超时** | 150 ms 内自动回退到静态校验过的 Trino 路由组 | 恢复路由策略服务并核对回退审计 |
