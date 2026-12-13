// 平台模型说明的数据源，与仓库 docs/concepts.md 保持完全一致。

export interface GuideSection {
  id: string;
  title: string;
}

export const GUIDE_SECTIONS: readonly GuideSection[] = [
  { id: 'flow', title: '一条查询怎么走' },
  { id: 'tenant', title: '定租户' },
  { id: 'rg', title: '定资源组与分组规则' },
  { id: 'target', title: '按数据源引擎选目标' },
  { id: 'limits', title: '分层限额' },
  { id: 'raise', title: '提额与审批' },
  { id: 'roles', title: '角色与权限' },
  { id: 'status', title: '已生效 vs 仅声明' },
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
  { term: '查询网关', code: 'uqp-gateway', def: '统一查询平台核心网关，负责认证、表级权限、定租户/资源组、Redis 并发/用量控制与零拷贝流式转发', where: 'Helm / GitOps（运行状态页只读）', who: '运维 / 平台管理员' },
  { term: '独占网关', code: 'uqp_tenant_gateway / uqp.owner-tenant / Helm dedicatedGateways', def: '按租户独立部署的查询网关实例，通过双向门禁与共享网关隔离（非本租户报 403 TENANT_GATEWAY_MISMATCH，共享侧拒单 403 USE_DEDICATED_GATEWAY 并提示独占入口）', where: 'Helm dedicatedGateways；租户管理 → 资源与隔离；审批与变更', who: '运维 / 平台管理员' },
  { term: '负载类型', code: 'workload: ADHOC / ETL / AGENT / CONSOLE', def: '请求的工作负载分类：人工查询（ADHOC）、调度作业（ETL）、智能体（AGENT）、控制台（CONSOLE）', where: '账号管理 → 服务账号；路由与分组 → 分组规则', who: '平台管理员 / 租户管理员' },
  { term: '资源池', code: '统称四类计算/代理资源', def: 'Trino Engine、Spark Engine、Spark Proxy、DB Proxy 的总称', where: '资源池管理', who: '平台管理员' },
  { term: 'Trino Engine', code: 'gateway_backend（单行）', def: '一个 Trino 计算引擎实例（对应一套 Trino 计算节点）', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: 'Trino 路由组', code: 'routing_group / trino_group', def: '将一组 Trino Engine 归并的逻辑路由标识，资源组与租户允许清单按此引用', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: 'Spark Engine', code: 'uqp_spark_pool', def: '一个 Spark Connect 计算池登记项及其总并发上限', where: '资源池管理 → Spark Engine', who: '平台管理员' },
  { term: 'Proxy 组', code: 'uqp_adapter_group（审计类型 adapter-group）', def: 'Spark Proxy 与 DB Proxy 的统称，对应 K8s Deployment + Headless Service，支持在控制台直接登记（POST /api/v1/adapter-groups）、配置与删除', where: '资源池管理 → Spark Engine / DB Proxy', who: '平台管理员' },
  { term: 'Spark Proxy', code: 'uqp_adapter_group (kind=SPARK, uqp-spark-adapter)', def: '承接 Spark 查询并转译至 Spark Connect 的无 Redis 代理组', where: '资源池管理 → Spark Engine', who: '平台管理员' },
  { term: 'DB Proxy', code: 'uqp_adapter_group (kind=DB, uqp-db-adapter)', def: '直连 MySQL / Doris / ClickHouse 的无 Redis 代理组', where: '资源池管理 → DB Proxy', who: '平台管理员' },
  { term: '租户', code: 'uqp_tenant', def: '业务线治理主体，拥有引擎配额、允许清单、归属成员与资源组', where: '租户管理', who: '平台管理员' },
  { term: '公共租户', code: "uqp_tenant.id='public'", def: '平台内置兜底租户，未配置部门或个人归属的人员默认归入此租户', where: '租户管理', who: '平台管理员' },
  { term: '租户归属', code: 'uqp_tenant_member (DEPT / PERSON)', def: '将部门（自动覆盖下级部门）或个人账号映射到指定租户的规则', where: '租户管理 → 成员与归属', who: '平台管理员' },
  { term: '允许清单', code: 'uqp_tenant_allow (TRINO / SPARK)', def: '租户可使用的 Trino 路由组与 Spark Engine 白名单', where: '租户管理 → 资源与隔离', who: '平台管理员' },
  { term: '租户配额', code: 'trino_quota / spark_quota', def: '租户在 Trino Engine 与 Spark Engine 上各自允许同时运行的总查询并发上限', where: '租户管理 → 配额与资源组', who: '平台管理员（租户管理员可申请调整）' },
  { term: '资源组', code: 'uqp_resource_group', def: '租户内的查询治理单元，配置按引擎并发、累计用量、单查询上限与目标计算引擎', where: '资源池管理 → 全平台资源组；租户管理 / 我的资源', who: '平台管理员 / 租户管理员（仅自定义资源组）' },
  { term: '默认资源组', code: 'uqp_resource_group.is_default=1', def: '每个租户唯一的兜底资源组，未命中任何分组规则的查询进入此组', where: '资源池管理 → 全平台资源组；租户管理', who: '仅平台管理员可改与切换' },
  { term: '自定义资源组', code: 'uqp_resource_group.is_default=0', def: '租户在默认资源组之外按场景（如 ETL、Agent）拆分的子资源组，额度受租户配额与默认组约束', where: '资源池管理 → 全平台资源组；租户管理 / 我的资源', who: '平台管理员 / 租户管理员' },
  { term: '分组规则', code: 'uqp_rg_rule', def: '决定 Trino / Spark / 直连 DB 查询落入本租户哪个资源组的优先级匹配规则', where: '路由与分组 → 分组规则；租户管理', who: '平台管理员 / 租户管理员' },
  { term: 'Trino 路由策略', code: 'uqp_trino_routing_policy', def: '控制 Trino 动态路由模式的平台策略：关闭（OFF）、影子对比（SHADOW）、灰度切流（CANARY）、全量启用（ACTIVE）', where: '路由与分组 → 路由策略', who: '平台管理员' },
  { term: 'Trino Engine 保护上限', code: 'uqp_trino_backstop', def: '写入单个 Trino Engine 自身兜底队列的总并发、排队与内存上限（底层通过 Trino 原生资源组实现）', where: '资源池管理 → Trino Engine', who: '平台管理员' },
  { term: '临时提额', code: 'uqp_quota_override（resource_group 非空）', def: '针对资源组（或组内单账号）临时提高并发或用量上限的有时效覆盖', where: '租户管理 / 我的资源', who: '平台管理员 / 租户管理员（仅自定义资源组）' },
  { term: '临时额外并发', code: 'uqp_quota_override（tenant 级）', def: '经审批签发的租户级临时额外 Trino/Spark 并发名额（可全租户共享或指定单账号）', where: '审批与变更 / 我的资源', who: '租户管理员申请，平台管理员审批' },
  { term: '租户配额调整', code: 'uqp_approval_request (kind=TENANT_QUOTA)', def: '申请调整租户 Trino/Spark 并发总配额、VIP 等级或默认资源组上限的审批单', where: '审批与变更 / 我的资源', who: '租户管理员申请，平台管理员审批' },
  { term: '查询安全红线', code: 'uqp_query_ceiling + uqp_tenant_query_ceiling + uqp_guard_rule', def: '平台单查询最长运行上限（全局默认 / 租户覆盖）与直连库保护规则的合称', where: '查询安全红线', who: '仅平台管理员' },
  { term: '直连库保护规则', code: 'uqp_guard_rule', def: '保护直连数据库（MySQL / Doris / ClickHouse）的单查询最长运行、最多返回行数、最多返回数据量与单实例并发上限', where: '查询安全红线', who: '仅平台管理员' },
  { term: '单实例并发上限', code: 'uqp_adapter_cap / max_concurrency_per_instance', def: '单个 Spark Proxy 或 DB Proxy 实例针对特定数据源（或 *）允许同时执行的查询上限', where: '资源池管理 → Spark Engine / DB Proxy；查询安全红线', who: '仅平台管理员' },
  { term: 'Trino 累计 CPU 时长', code: 'cpu_1d_sec / cpu_7d_sec（Redis cpu）', def: '资源组或单账号在今日 / 近 7 天累计消耗的 Trino CPU 时长', where: '资源组编辑；用量审计', who: '平台管理员 / 租户管理员' },
  { term: 'Spark 累计占池时长', code: 'spark_1d_sec / spark_7d_sec（Redis spark）', def: '资源组或单账号在今日 / 近 7 天累计占用 Spark Engine 的时长', where: '资源组编辑；用量审计', who: '平台管理员 / 租户管理员' },
  { term: '占位', code: 'Redis uqp:slot:p:{id} / uqp:slot:q:{id}', def: '查询网关在 Redis 中为运行中业务查询登记的并发槽位记录', where: '用量审计（查看与强制释放）', who: '网关自动管理，平台管理员可强制释放' },
  { term: '用量清零', code: 'POST /api/v1/usage/reset', def: '清除指定资源组（或单账号）今日或近 7 天的 Trino CPU / Spark 累计用量计数', where: '用量审计；概览', who: '平台管理员 / 租户管理员（本租户）' },
  { term: '强制释放并发', code: 'POST /api/v1/slots/release', def: '手动释放异常滞留的已绑定查询占位（仅限已绑定 queryId，p_ 开头 60 秒自动过期）', where: '用量审计', who: '仅平台管理员' },
  { term: '平台管理员', code: 'platformAdmin=true', def: '拥有全平台资源池、租户、数据源、查询安全红线、审批与系统运维全部权限的管理员', where: 'Console 配置', who: '平台运维' },
  { term: '租户管理员', code: 'uqp_tenant_admin', def: '管理所属租户的自定义资源组、分组规则、服务账号、用量审计与提交审批申请的管理员', where: '租户管理 → 成员与归属', who: '平台管理员指定' },
  { term: '服务账号', code: 'uqp_service_account', def: '面向调度作业、智能体等程序调用的非个人身份账号（svc_ 开头），绑定固定租户与负载类型', where: '账号管理 → 服务账号', who: '平台管理员 / 租户管理员' },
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
    item: '最长运行取 min(资源组值, 租户覆盖, 全局默认)；CPU 时长 / 扫描量 / 内存按资源组设置下发 Trino 会话属性',
    where: '查询安全红线 + 资源组单查询上限',
    who: '红线仅平台管理员；资源组单查询可由租户管理员收紧',
    onHit: 'Trino Engine 在执行超过阈值时终止查询报错',
  },
];

export const LIMITS_SPARK: readonly LimitRow[] = [
  {
    layer: '1. 资源组并发',
    item: 'sparkMaxConcurrency（全组）、sparkMaxConcurrencyPerAccount（每账号）',
    where: '资源池管理 → 全平台资源组；租户管理 / 我的资源',
    who: '平台管理员 / 租户管理员（仅自定义组，上限受租户 Spark 配额约束）',
    onHit: '网关拒单 429（Retry-After: 5），错误码 CONCURRENCY_GROUP / CONCURRENCY_ACCOUNT',
  },
  {
    layer: '2. 资源组用量',
    item: '今日 / 近 7 天「Spark 累计占池时长」（全组 / 每账号）',
    where: '同上',
    who: '同上',
    onHit: '网关拒单 429，错误码 SPARK_1D / SPARK_7D / ACCOUNT_SPARK_1D / ACCOUNT_SPARK_7D（返回 resetAt）',
  },
  {
    layer: '3. 租户配额',
    item: '租户 Spark 并发总配额 + 生效中的「临时额外并发」',
    where: '租户管理；审批与变更',
    who: '平台管理员（租户管理员可走审批申请）',
    onHit: '网关拒单 429（Retry-After: 5），错误码 TENANT_QUOTA_FULL',
  },
  {
    layer: '4. Spark Engine 并发上限',
    item: 'uqp_spark_pool.max_concurrency（未登记时网关默认 DEFAULT_SPARK_POOL_CAP = 20）',
    where: '资源池管理 → Spark Engine',
    who: '仅平台管理员',
    onHit: '网关拒单 429（Retry-After: 5），错误码 POOL_FULL',
  },
  {
    layer: '5. Spark Proxy 单实例并发上限',
    item: 'uqp_adapter_cap（未配置时默认 SPARK_DEFAULT_INSTANCE_CAP = 20）',
    where: '资源池管理 → Spark Engine（Spark Proxy 单实例并发上限）',
    who: '仅平台管理员',
    onHit: 'Spark Proxy 实例级限流拒绝',
  },
  {
    layer: '6. 单查询最长运行',
    item: 'min(资源组 Spark 最长运行, 租户覆盖, 全局默认)',
    where: '查询安全红线 + 资源组单查询上限',
    who: '红线仅平台管理员；资源组可收紧',
    onHit: 'Spark Proxy 超时取消作业',
  },
];

export const LIMITS_DB: readonly LimitRow[] = [
  {
    layer: '1. 资源组并发',
    item: 'dbMaxConcurrency（全组）、dbMaxConcurrencyPerAccount（每账号）；不计累计用量',
    where: '资源池管理 → 全平台资源组；租户管理 / 我的资源',
    who: '平台管理员 / 租户管理员（自定义组不可突破默认组 DB 上限）',
    onHit: '网关拒单 429（Retry-After: 5），错误码 CONCURRENCY_GROUP / CONCURRENCY_ACCOUNT',
  },
  {
    layer: '2. 租户配额',
    item: '无租户配额（DB 查询不占租户 Trino / Spark 配额）',
    where: '—',
    who: '—',
    onHit: '不适用',
  },
  {
    layer: '3. DB Proxy 单实例并发上限',
    item: 'uqp_adapter_cap（优先）或直连库保护规则 maxConcurrencyPerInstance（未配置时默认规则为 10）',
    where: '资源池管理 → DB Proxy；查询安全红线',
    who: '仅平台管理员',
    onHit: 'DB Proxy 实例级限流拒绝',
  },
  {
    layer: '4. 直连库保护规则',
    item: '最长运行、最多返回行数、最多返回数据量（默认兜底：300 秒 / 100,000 行 / 64 MiB）；租户规则优先于全局规则',
    where: '查询安全红线 → 直连库保护规则',
    who: '仅平台管理员',
    onHit: 'DB Proxy 在超过时长 / 行数 / 字节数上限时中断查询',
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
    afterApprove: '审批后更新 uqp_tenant.isolation_json。独占申请进入待交付（DELIVERY_PENDING）。Trino / Spark 由引擎提供方交付，平台管理员登记并验证接入。UQP 独占网关或 DB Proxy 由运维通过 Helm / GitOps 部署。确认独占网关交付时填写入口地址，启用双向门禁。其他隔离模式直接生效。',
  },
  {
    kind: 'RESOURCE_SCALE',
    name: '资源池扩容',
    autoApply: '仅已登记 Spark Engine 自动改上限',
    afterApprove: '对已登记的 Spark Engine 申请调整并发上限时，审批后自动生效。其他扩容进入待交付（DELIVERY_PENDING）。Trino / Spark 由引擎提供方调整容量，平台管理员核对登记并验证接入。UQP DB Proxy 由运维通过 Helm / GitOps 扩容，验证后确认交付。',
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
  { capability: '概览（#/overview）', platform: '全平台汇总、租户一览、资源组实时水位', tenant: '仅所管租户配额、水位与待办' },
  { capability: '租户管理（#/tenants）', platform: '全部租户增删改、配额、归属成员、租户管理员配置', tenant: '不可访问（重定向至概览）' },
  { capability: '我的资源（#/my-resources）', platform: '可访问（通常使用租户管理）', tenant: '查看本租户配额/隔离/默认资源组（只读）、管理自定义资源组、管理组内临时提额、发起审批申请' },
  { capability: '资源池管理（#/resources）', platform: '管理 Trino Engine + 保护上限、Spark Engine、登记与管理 Spark Proxy / DB Proxy、全平台资源组', tenant: '不可访问' },
  { capability: '默认资源组', platform: '可编辑、可切换默认资源组', tenant: '只读（不可修改配额，不可切换默认组，需发起配额申请）' },
  { capability: '自定义资源组', platform: '全平台任意租户增删改与跨租户迁移', tenant: '仅本租户增删改（不得超过租户各引擎配额、不得超过默认组用量/DB 上限）' },
  { capability: '路由与分组（#/trino-routing）', platform: '配置 Trino 路由策略（关闭/影子/灰度/全量）+ 试算 + 全平台分组规则', tenant: '只读查看 Trino 路由策略，管理本租户的分组规则与试算' },
  { capability: '数据源管理（#/datasources）', platform: '数据源目录、DB Proxy 绑定、租户授权与直连库加密凭据托管（Spark 由 Spark Proxy 配置管理）', tenant: '不可访问' },
  { capability: '账号管理（#/accounts）', platform: '全部服务账号、签发/吊销 Token、HR 归属查询、按人吊销', tenant: '仅本租户服务账号与 Token、本租户成员 HR 归属查询；不可按人吊销' },
  { capability: '查询安全红线（#/query-guards）', platform: '配置全局/租户单查询最长运行上限与直连库保护规则', tenant: '不可访问（仅平台管理员）' },
  { capability: '用量审计（#/usage）', platform: '查看全平台实时并发与 1d/7d 用量、用量清零、强制释放并发', tenant: '仅看本租户用量与本租户用量清零；不可强制释放并发、不可看 Spark Engine 全池在跑数' },
  { capability: '审批与变更（#/changes）', platform: '审批全部申请、确认交付、查看并回滚全平台变更记录', tenant: '查看本租户审批单与变更记录（不可自审、不可回滚平台级对象）' },
  { capability: '系统运维（#/system）', platform: '查看运行状态与管理入口允许网段', tenant: '不可访问' },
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
    note: '完整闭环生效：隔离声明 / 审批 → 运维按 Helm dedicatedGateways 人工部署独立网关并注入 uqp.owner-tenant → 控制台确认交付或直接登记入口地址至 uqp_tenant_gateway → 独占网关拒绝非本租户（403 TENANT_GATEWAY_MISMATCH），共享网关拒绝已交付租户并提示独占入口地址（403 USE_DEDICATED_GATEWAY）。',
  },
  {
    item: '租户允许清单（Trino 路由组 / Spark Engine）',
    status: 'live',
    note: '控制台保存资源组强校验，查询网关运行时加载并强校验 uqp_tenant_allow，Trino 动态路由护栏拦截清单外的候选路由组。',
  },
  {
    item: '独占 Proxy 组隔离（owner_tenant）',
    status: 'live',
    note: '查询网关强校验 owner_tenant（非归属租户报 403 ADAPTER_POOL_FORBIDDEN），控制台凭据接口校验独占池专属 token。',
  },
  {
    item: '数据源租户访问授权（authorizedTenants）',
    status: 'partial',
    note: '仅限制独占 DB Proxy 拉取连接凭据（未授权报 403 POOL_DATASOURCE_DENIED）；共享 DB Proxy、Trino 与 Spark（由 Spark Proxy 部署配置直接管理连接，不从 Console 拉取凭据）在查询运行时不读取该表。',
  },
  {
    item: '资源隔离策略声明（isolation_json）',
    status: 'declared',
    note: '查询网关不直接读取 isolation_json。控制台隔离表单收口为「共享 / 独占」两档；独占网关与独占 Proxy 组分别通过 uqp_tenant_gateway（配合 uqp.owner-tenant）和 owner_tenant 实际生效，未自动拆分的独占标签作为审批与交付触发依据。',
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
    item: '资源组按引擎独立并发（Trino / Spark / DB）',
    status: 'live',
    note: 'V8 起全链路生效：控制台按引擎校验，查询网关 Redis 按 uqp:conc:rg_z:{rg}:<engine> 独立限流，uqp-usage-meter 按引擎释放。',
  },
  {
    item: '租户级单查询最长运行上限与直连库保护规则',
    status: 'live',
    note: 'V7 起生效：查询网关按 min(资源组, 租户覆盖, 全局默认) 与租户优先规则下发。',
  },
];
