// 平台模型说明的数据源，与仓库 docs/design.md §2 术语表保持完全一致。

export interface GuideSection {
  id: string;
  title: string;
}

export const GUIDE_SECTIONS: readonly GuideSection[] = [
  { id: 'flow', title: '一条查询怎么走' },
  { id: 'tenant', title: '定租户' },
  { id: 'rg', title: '定资源组与分组规则' },
  { id: 'target', title: '分析、开发与批处理' },
  { id: 'limits', title: '分层限额' },
  { id: 'raise', title: '提额与审批' },
  { id: 'roles', title: '角色与权限' },
  { id: 'status', title: '配置生效范围' },
  { id: 'glossary', title: '术语速查' },
];

export const HELP_GUIDE: Record<string, string> = {
  quota: 'limits',
  allowList: 'target',
  tenantAdmins: 'roles',
  builtInTenant: 'tenant',
  members: 'tenant',

  defaultGroup: 'rg',
  rules: 'rg',
  ruleConditions: 'rg',
  ruleWorkload: 'rg',

  concurrency: 'limits',
  usageLimits: 'limits',
  queryLimits: 'limits',
  releaseSlot: 'limits',
  submitting: 'limits',

  raiseValues: 'raise',
  sparkPool: 'target',

  workload: 'flow',
  analyticEntry: 'flow',
  servingEntry: 'flow',
  trusted: 'status',
  personRevoke: 'roles',

  queryCeiling: 'limits',
  guardPriority: 'limits',
  other: 'limits',
  guardCap: 'limits',
  adapterCap: 'limits',

  backstop: 'limits',
  suggested: 'limits',
  bsConcurrency: 'limits',
  bsQueued: 'limits',
  bsMemory: 'limits',
  bsWeight: 'limits',

  strategy: 'glossary',
  catalog: 'glossary',
  permissionName: 'glossary',
  secret: 'glossary',
  changeLog: 'roles',
};

export interface GlossaryItem {
  term: string;
  code: string;
  def: string;
  where: string;
  who: string;
}

export const GLOSSARY: readonly GlossaryItem[] = [
  { term: '查询网关', code: 'uqp-gateway', def: 'Trino 分析入口，负责认证、表级授权、租户与资源组匹配、并发和用量控制', where: 'Helm / GitOps（运行状态页只读）', who: '运维 / 平台管理员' },
  { term: '独占网关', code: 'uqp_tenant_gateway / uqp.owner-tenant / Helm dedicatedGateways', def: '按租户独立部署的查询网关实例，通过双向门禁与共享网关隔离（非本租户报 403 TENANT_GATEWAY_MISMATCH，共享侧拒单 403 USE_DEDICATED_GATEWAY 并提示独占入口）', where: 'Helm dedicatedGateways；租户管理 → 资源与隔离；审批与变更', who: '运维 / 平台管理员' },
  { term: '负载类型', code: 'workload: ADHOC / ETL / AGENT / CONSOLE', def: '请求的工作负载分类：人工查询（ADHOC）、调度作业（ETL）、智能体（AGENT）、控制台（CONSOLE）', where: '账号管理 → 服务账号；路由与分组 → 分组规则', who: '平台管理员 / 租户管理员' },
  { term: '企业数据角色', code: 'READ / WRITE', def: '企业权限中心按表分别授权读写。命中资源组或拥有管理角色不会自动取得表权限。', where: '企业权限中心', who: '企业数据授权管理人员' },
  { term: '资源池', code: 'Trino Engine / Spark Engine', def: '已登记的计算资源。Proxy 组仅用于核对旧版配置', where: '资源池管理', who: '平台管理员' },
  { term: 'Trino Engine', code: 'gateway_backend（单行）', def: '一个 Trino 计算引擎实例（对应一套 Trino 计算节点）', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: 'Trino 路由组', code: 'routing_group / trino_group', def: '将一组 Trino Engine 归并的逻辑路由标识，资源组与租户允许清单按此引用', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: 'Spark Engine', code: 'uqp_spark_pool', def: '一个 Spark Connect 计算池登记项及其总并发上限', where: '资源池管理 → Spark Engine', who: '平台管理员' },
  { term: 'Proxy 组', code: 'uqp_adapter_group（审计类型 adapter-group）', def: '旧版代理的登记信息，登记操作不会部署服务', where: '资源池管理 → Spark Engine / DB Proxy', who: '平台管理员' },
  { term: 'Spark Proxy', code: 'uqp_adapter_group (kind=SPARK, uqp-spark-adapter)', def: '旧版 Spark 代理。工作台现在可直连 Spark Connect', where: '资源池管理 → Spark Engine', who: '平台管理员' },
  { term: 'DB Proxy', code: 'uqp_adapter_group (kind=DB, uqp-db-adapter)', def: '旧版数据库代理。当前分析网关通过 Trino 已接入的 Catalog 查询外部数据', where: '资源池管理 → DB Proxy', who: '平台管理员' },
  { term: '租户', code: 'uqp_tenant', def: '业务线治理主体，拥有引擎配额、允许清单、归属成员与资源组', where: '租户管理', who: '平台管理员' },
  { term: '公共租户', code: "uqp_tenant.id='public'", def: '平台内置兜底租户，未配置部门或个人归属的人员默认归入此租户', where: '租户管理', who: '平台管理员' },
  { term: '租户归属', code: 'uqp_tenant_member (DEPT / PERSON)', def: '将部门（自动覆盖下级部门）或个人账号映射到指定租户的规则', where: '租户管理 → 成员与归属', who: '平台管理员' },
  { term: '允许清单', code: 'uqp_tenant_allow (TRINO / SPARK)', def: '租户可使用的 Trino 路由组与 Spark Engine 白名单', where: '租户管理 → 资源与隔离', who: '平台管理员' },
  { term: '租户配额', code: 'trino_quota / spark_quota', def: '租户在 Trino Engine 与 Spark Engine 上各自允许同时运行的总查询并发上限', where: '租户管理 → 配额与资源组', who: '平台管理员（租户管理员可申请调整）' },
  { term: '资源组', code: 'uqp_resource_group', def: '租户内的查询治理单元，配置按引擎并发、累计用量、单查询上限与目标计算引擎', where: '资源池管理 → 全平台资源组；租户管理 / 我的资源', who: '平台管理员 / 租户管理员（仅自定义资源组）' },
  { term: '默认资源组', code: 'uqp_resource_group.is_default=1', def: '每个租户唯一的兜底资源组，未命中任何分组规则的查询进入此组', where: '资源池管理 → 全平台资源组；租户管理', who: '仅平台管理员可改与切换' },
  { term: '自定义资源组', code: 'uqp_resource_group.is_default=0', def: '租户在默认资源组之外按场景（如 ETL、Agent）拆分的子资源组，额度受租户配额与默认组约束', where: '资源池管理 → 全平台资源组；租户管理 / 我的资源', who: '平台管理员 / 租户管理员' },
  { term: '分组规则', code: 'uqp_rg_rule', def: '按优先级确定网关接收的 Trino 查询落入哪个租户资源组', where: '路由与分组 → 分组规则；租户管理', who: '平台管理员 / 租户管理员' },
  { term: 'Trino 路由策略', code: 'uqp_trino_routing_policy', def: '控制 Trino 动态路由模式的平台策略：关闭（OFF）、影子对比（SHADOW）、灰度切流（CANARY）、全量启用（ACTIVE）', where: '路由与分组 → 路由策略', who: '平台管理员' },
  { term: 'Trino Engine 保护上限', code: 'uqp_trino_backstop', def: '写入单个 Trino Engine 自身兜底队列的总并发、排队与内存上限（底层通过 Trino 原生资源组实现）', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: '临时提额', code: 'uqp_quota_override（resource_group 非空）', def: '针对资源组（或组内单账号）临时提高并发或用量上限的有时效覆盖', where: '租户管理 / 我的资源', who: '平台管理员 / 租户管理员（仅自定义资源组）' },
  { term: '临时额外并发', code: 'uqp_quota_override（tenant 级）', def: '经审批签发的租户级临时额外 Trino/Spark 并发名额（可全租户共享或指定单账号）', where: '审批与变更 / 我的资源', who: '租户管理员申请，平台管理员审批' },
  { term: '租户配额调整', code: 'uqp_approval_request (kind=TENANT_QUOTA)', def: '申请调整租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限的审批单', where: '审批与变更 / 我的资源', who: '租户管理员申请，平台管理员审批' },
  { term: '查询安全红线', code: 'uqp_query_ceiling + uqp_tenant_query_ceiling + uqp_guard_rule', def: '平台单查询最长运行上限（全局默认 / 租户覆盖）与直连库保护规则的合称', where: '查询安全红线', who: '仅平台管理员' },
  { term: '直连库保护规则', code: 'uqp_guard_rule', def: '旧版数据库代理的运行、返回行数和并发限制，不适用于 Trino Catalog', where: '查询安全红线', who: '仅平台管理员' },
  { term: '单实例并发上限', code: 'uqp_adapter_cap / max_concurrency_per_instance', def: '旧版代理对单个数据源或所有数据源的并发限制', where: '资源池管理 → Spark Engine / DB Proxy；查询安全红线', who: '仅平台管理员' },
  { term: 'Trino 累计 CPU 时长', code: 'cpu_1d_sec / cpu_7d_sec（Redis cpu）', def: '资源组或单账号在今日 / 近 7 天累计消耗的 Trino CPU 时长', where: '资源组编辑；用量审计', who: '平台管理员 / 租户管理员' },
  { term: 'Spark 累计占池时长', code: 'spark_1d_sec / spark_7d_sec（Redis spark）', def: '资源组或单账号在今日 / 近 7 天累计占用 Spark Engine 的时长', where: '资源组编辑；用量审计', who: '平台管理员 / 租户管理员' },
  { term: '占位', code: 'Redis uqp:slot:p:{id} / uqp:slot:q:{id}', def: '查询网关在 Redis 中为运行中业务查询登记的并发槽位记录', where: '用量审计（查看与强制释放）', who: '网关自动管理，平台管理员可强制释放' },
  { term: '用量清零', code: 'POST /api/v1/usage/reset', def: '清除指定资源组（或单账号）今日或近 7 天的 Trino CPU / Spark 累计用量计数', where: '用量审计；概览', who: '平台管理员 / 租户管理员（本租户）' },
  { term: '强制释放并发', code: 'POST /api/v1/slots/release', def: '手动释放异常滞留的已绑定查询占位（仅限已绑定 queryId，p_ 开头 60 秒自动过期）', where: '用量审计', who: '仅平台管理员' },
  { term: '平台管理员', code: 'platformAdmin=true', def: '拥有全平台资源池、租户、数据源、查询安全红线、审批与系统运维全部权限的管理员', where: 'Console 配置', who: '平台运维' },
  { term: '租户管理员', code: 'uqp_tenant_admin', def: '管理所属租户的自定义资源组、分组规则、服务账号、用量审计与提交审批申请的管理员', where: '租户管理 → 成员与归属', who: '平台管理员指定' },
  { term: '服务账号', code: 'uqp_service_account', def: '面向程序调用的非个人账号，绑定租户与负载类型。智能体保存个人查询须使用用户本人的凭据', where: '账号管理 → 服务账号', who: '平台管理员 / 租户管理员' },
  { term: 'Token', code: 'uqp_sa_token (standard / trusted)', def: '签发给服务账号的三段式 JWT 凭证；standard 为常规长期凭据，trusted 为受限短期凭据（上限 7 天）', where: '账号管理 → 服务账号', who: '平台管理员 / 租户管理员' },
  { term: '个人 Token 吊销', code: 'uqp_person_revocation', def: '按个人账号设定吊销时间点，早于该时间点签发且未过期的个人 Token 全部失效', where: '账号管理 → 按人吊销', who: '仅平台管理员' },
  { term: '入口允许网段', code: 'uqp_allowed_network', def: '控制允许接入统一查询网关的客户端来源 CIDR 白名单', where: '系统运维 → 入口允许网段', who: '仅平台管理员' },
];

export interface LimitRow {
  layer: string;
  item: string;
  where: string;
  who: string;
  onHit: string;
}

export const LIMITS_TRINO: readonly LimitRow[] = [
  {
    layer: '1. 资源组并发',
    item: 'trinoMaxConcurrency（全组）、trinoMaxConcurrencyPerAccount（每账号）',
    where: '资源池管理 → 全平台资源组；租户管理 / 我的资源',
    who: '平台管理员 / 租户管理员（仅自定义组，上限受租户 Trino 配额约束）',
    onHit: '网关拒单 429（Retry-After: 5），错误码 CONCURRENCY_GROUP / CONCURRENCY_ACCOUNT',
  },
  {
    layer: '2. 资源组用量',
    item: '今日 / 近 7 天「Trino 累计 CPU 时长」（全组 / 每账号）',
    where: '同上',
    who: '同上（自定义组不可突破默认组上限）',
    onHit: '网关拒单 429，错误码 CPU_1D / CPU_7D / ACCOUNT_CPU_1D / ACCOUNT_CPU_7D（返回 resetAt）',
  },
  {
    layer: '3. 租户配额',
    item: '租户 Trino 并发总配额 + 生效中的「临时额外并发」',
    where: '租户管理；审批与变更',
    who: '平台管理员（租户管理员可走审批申请）',
    onHit: '网关拒单 429（Retry-After: 5），错误码 TENANT_QUOTA_FULL',
  },
  {
    layer: '4. Trino Engine 保护上限',
    item: '单个 Trino Engine 的整集群 / 业务查询 / 其他兜底最大并发、排队数与内存（底层由 Trino 原生资源组执行）',
    where: '资源池管理 → Trino Engine',
    who: '仅平台管理员',
    onHit: '网关不拒单，由 Trino Engine 内部排队；超过排队上限时由 Trino 拒单',
  },
  {
    layer: '5. 单查询上限',
    item: '运行时长优先使用租户上限，未配置时使用全局默认值，再与资源组上限取较小值。CPU 时长、扫描量和内存按资源组设置下发。',
    where: '查询安全红线 + 资源组单查询上限',
    who: '红线仅平台管理员；资源组单查询可由租户管理员收紧',
    onHit: 'Trino Engine 在执行超过阈值时终止查询报错',
  },
];

export const LIMITS_SPARK: readonly LimitRow[] = [
  {
    layer: '租户 Spark 配额',
    item: 'sparkQuota',
    where: '租户管理',
    who: '平台管理员',
    onHit: '配额为零时，工作台拒绝直连请求（SPARK_QUOTA_ZERO）。',
  },
  {
    layer: '工作台直连并发',
    item: '按租户配额与工作台 Spark Connect 并发上限中的较低值检查',
    where: 'Workspace 部署配置',
    who: '工作台运维人员',
    onHit: '租户占位已满时返回 SPARK_ETL_CONCURRENCY_FULL。此项不控制 Airflow 的 Kubernetes Spark 作业。',
  },
];

export const LIMITS_DB: readonly LimitRow[] = [
  {
    layer: '外部数据源',
    item: '已接入的 Trino Catalog',
    where: 'Trino 目录与网关数据源配置',
    who: 'Trino 运维人员与平台管理员',
    onHit: '沿用 Trino 查询限额，数据源自身限制仍然生效。',
  },
  {
    layer: '旧版代理配置',
    item: 'DB Proxy 并发与直连库保护规则',
    where: '资源池管理、查询安全红线',
    who: '平台管理员',
    onHit: '仅供旧配置核对，不适用于当前 Trino 查询。',
  },
];

export interface RaiseKindRow {
  kind: string;
  name: string;
  autoApply: string;
  afterApprove: string;
}

export const RAISE_KINDS: readonly RaiseKindRow[] = [
  {
    kind: 'TENANT_QUOTA',
    name: '租户配额调整',
    autoApply: '自动生效',
    afterApprove: '自动更新租户 Trino / Spark 配额、VIP 等级与默认资源组并发上限 → 状态变为已生效（APPROVED）',
  },
  {
    kind: 'TENANT_EXTRA_CONCURRENCY',
    name: '临时额外并发',
    autoApply: '自动生效',
    afterApprove: '自动签发租户级临时额外并发记录（uqp_quota_override）→ 状态变为已生效（APPROVED）',
  },
  {
    kind: 'RESOURCE_ISOLATION',
    name: '隔离等级调整',
    autoApply: '仅更新策略标签',
    afterApprove: '审批后更新 uqp_tenant.isolation_json。独占申请进入待交付（DELIVERY_PENDING）。Trino / Spark 由引擎提供方交付，平台管理员登记并验证接入。独占分析网关由运维人员部署。确认独占网关交付时填写入口地址，启用双向门禁。其他隔离模式直接生效。',
  },
  {
    kind: 'RESOURCE_SCALE',
    name: '资源池扩容',
    autoApply: '仅已登记 Spark Engine 自动改上限',
    afterApprove: '对已登记的 Spark Engine 申请调整并发上限时，审批后自动生效。其他扩容进入待交付（DELIVERY_PENDING）。Trino / Spark 由引擎提供方调整容量，平台管理员核对登记并验证接入。旧版代理扩容记录不适用于当前部署。',
  },
];

export interface RaiseWayRow {
  way: string;
  initiator: string;
  approval: string;
  scope: string;
  where: string;
}

export const RAISE_WAYS: readonly RaiseWayRow[] = [
  {
    way: '临时提额',
    initiator: '平台管理员 / 租户管理员',
    approval: '不需要（直接生效；租户管理员仅可对自定义资源组操作，改默认组报 403 DEFAULT_RG_PROTECTED，且不突破租户与默认组上限）',
    scope: '单个资源组（或组内单个账号）的并发 / 用量上限',
    where: '租户管理 / 我的资源 → 临时提额',
  },
  {
    way: '临时额外并发',
    initiator: '租户管理员发起（平台管理员亦可直接签发）',
    approval: '需要平台管理员审批',
    scope: '整个租户的 Trino 或 Spark 并发配额（可全租户共享或指定单账号，带有效时长）',
    where: '我的资源发起 → 审批与变更批准',
  },
  {
    way: '租户配额调整',
    initiator: '租户管理员发起（平台管理员亦可直接编辑租户）',
    approval: '需要平台管理员审批',
    scope: '长期修改租户 Trino / Spark 并发总配额、VIP 等级或默认资源组上限',
    where: '我的资源发起 → 审批与变更批准',
  },
];

export interface RoleRow {
  capability: string;
  platform: string;
  tenant: string;
}

export const ROLE_ROWS: readonly RoleRow[] = [
  { capability: '概览（#/gov-overview）', platform: '全平台汇总、租户一览、资源组实时水位', tenant: '仅所管租户配额、水位与待办' },
  { capability: '租户管理（#/gov-tenants）', platform: '全部租户增删改、配额、归属成员、租户管理员配置', tenant: '不可访问（重定向至概览）' },
  { capability: '我的资源（#/gov-my-resources）', platform: '可访问（通常使用租户管理）', tenant: '查看本租户配额/隔离/默认资源组（只读）、管理自定义资源组、管理组内临时提额、发起审批申请' },
  { capability: '资源池管理（#/gov-resources）', platform: '管理 Trino 集群、保护上限、Spark 计算池登记和全平台资源组', tenant: '不可访问' },
  { capability: '默认资源组', platform: '可编辑、可切换默认资源组', tenant: '只读（不可修改配额，不可切换默认组，需发起配额申请）' },
  { capability: '自定义资源组', platform: '全平台任意租户增删改与跨租户迁移', tenant: '仅本租户增删改（不得超过租户各引擎配额、不得超过默认组用量/DB 上限）' },
  { capability: '路由与分组（#/gov-routing）', platform: '配置 Trino 路由策略（关闭/影子/灰度/全量）+ 试算 + 全平台分组规则', tenant: '只读查看 Trino 路由策略，管理本租户的分组规则与试算' },
  { capability: '数据源管理（#/gov-datasources）', platform: '维护数据源目录和权限标识，核对旧版代理配置', tenant: '不可访问' },
  { capability: '账号管理（#/gov-accounts）', platform: '全部服务账号、签发/吊销 Token、HR 归属查询、按人吊销', tenant: '仅本租户服务账号与 Token、本租户成员 HR 归属查询；不可按人吊销' },
  { capability: '查询安全红线（#/gov-query-guards）', platform: '配置全局/租户单查询最长运行上限与直连库保护规则', tenant: '不可访问（仅平台管理员）' },
  { capability: '用量审计（#/gov-usage）', platform: '查看全平台实时并发与 1d/7d 用量、用量清零、强制释放并发', tenant: '仅看本租户用量与本租户用量清零；不可强制释放并发、不可看 Spark Engine 全池在跑数' },
  { capability: '审批与变更（#/gov-changes）', platform: '审批全部申请、确认交付、查看并回滚全平台变更记录', tenant: '查看本租户审批单与变更记录（不可自审、不可回滚平台级对象）' },
  { capability: '系统运维（#/gov-system）', platform: '查看运行状态与管理入口允许网段', tenant: '不可访问' },
];

export type FeatureStatus = 'live' | 'partial' | 'declared';

export interface StatusRow {
  item: string;
  status: FeatureStatus;
  note: string;
}

export const STATUS_ROWS: readonly StatusRow[] = [
  {
    item: '独占网关（uqp_tenant_gateway + uqp.owner-tenant + Helm dedicatedGateways）',
    status: 'live',
    note: '部署并完成交付后生效。隔离声明 / 审批 → 运维按 Helm dedicatedGateways 人工部署独立网关并注入 uqp.owner-tenant → 控制台确认交付或直接登记入口地址至 uqp_tenant_gateway → 独占网关拒绝非本租户（403 TENANT_GATEWAY_MISMATCH），共享网关拒绝已交付租户并提示独占入口地址（403 USE_DEDICATED_GATEWAY）。',
  },
  {
    item: '租户允许清单（Trino 路由组 / Spark Engine）',
    status: 'partial',
    note: 'Console 校验资源登记，分析网关检查租户可用的 Trino 路由组。工作台的 Spark Connect 连接需单独配置。',
  },
  {
    item: '旧版代理和在线入口（owner_tenant / serving）',
    status: 'declared',
    note: '保留历史配置与审批信息。当前部署不包含独立在线查询网关、Spark Proxy 或 DB Proxy。',
  },
  {
    item: '数据源租户访问授权（authorizedTenants）',
    status: 'partial',
    note: '此字段用于旧版代理的凭据访问控制。业务表读写须核对企业权限中心的数据角色与表授权。',
  },
  {
    item: '资源隔离策略声明（isolation_json）',
    status: 'declared',
    note: '用于记录租户资源要求和发起审批。实际隔离范围取决于已交付的网关、路由与计算资源。',
  },
  {
    item: 'VIP 等级（NONE / P0 / P1 / P2）',
    status: 'declared',
    note: '仅作为标签 uqp.vip 透传给 Trino、请求头 X-Uqp-Vip-Tier 透传给外部动态路由服务。Trino Engine 保护上限仅按 uqp.wl 分组且同步时会清理非托管的 Trino 原生资源组，平台自身不据此提权。',
  },
  {
    item: '受信 Token 免网段校验（level=trusted）',
    status: 'live',
    note: '查询网关跳过来源网段校验并记录 TRUSTED_ACCESS 审计日志（签发最长有效期限制为 7 天）。',
  },
  {
    item: 'Trino 路由策略热切 OFF 与灰度算法',
    status: 'partial',
    note: '若网关静态配置非 OFF，数据库热更 mode=OFF 存在未覆盖静态配置的已知缺陷；CANARY 灰度当前按随机百分比切流而非稳定哈希。',
  },
  {
    item: '资源组并发与直连 Spark 配额',
    status: 'partial',
    note: '网关限制 Trino 查询并发。工作台直连 Spark Connect 时取租户配额与工作台并发上限中的较小值。跨副本计数依赖 Redis，并发申请时可能短时超限。',
  },
  {
    item: '租户级单查询最长运行上限与直连库保护规则',
    status: 'partial',
    note: '网关对 Trino 查询执行适用的运行时间限制，旧版直连库保护规则不适用于 Trino Catalog。',
  },
];
