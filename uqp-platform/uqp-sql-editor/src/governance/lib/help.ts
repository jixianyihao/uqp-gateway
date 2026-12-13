// 概念说明：每个概念只在这里写一次，页面上用“?”按钮引用（components/Tip.tsx）。
import { useAppStore } from '../store/appStore';

const zone = (): string => {
  const off = useAppStore.getState().dayOffset;
  return off === '+08:00' ? '东八区' : `UTC${off}`;
};

export const HELP: Record<string, string | (() => string)> = {
  // 租户
  quota: '租户在单个引擎上可同时运行的查询上限。',
  allowList: '资源组只能使用清单内的 Trino 路由组和 Spark Engine。仅分配给一个租户时为独占，多个租户共用时为共享。',
  tenantAdmins:
    '租户管理员可管理本租户的自定义资源组（默认资源组仅只读查看）、临时提额、分组规则、用量、服务账号（仅可签发普通 Token），并可提交配额调整与扩容审批。租户级额外并发与默认资源组由平台管理员配置。',
  builtInTenant: '未归属任何业务租户的个人账号均归入公共租户，不可删除。',
  members: '个人账号按部门归属（含下级部门），也可单独指定个人。服务账号在创建时指定所属租户。',
  defaultGroup: '未命中任何分组规则的查询进入该默认资源组。',

  // 资源组、用量
  concurrency:
    '按计算引擎（Trino Engine / Spark Engine / DB Proxy）分别设置并发上限，避免直连库轻量查询、Trino 交互分析与 Spark 重计算互相挤占；留空表示组内不限（仍受租户配额与资源池上限约束）。',
  usageLimits: () => `Trino 按累计 CPU 时长统计，Spark 按累计占池时长统计；“今天”按${zone()}自然日切分。`,
  queryLimits: '超出后自动终止查询。运行时长留空沿用平台上限，其余留空表示不限。',
  sparkPool: '所有使用该 Spark Engine 的资源组共享并发上限，达到上限后新 Spark 查询将被拒绝。',
  releaseSlot: '查询结束后并发计数会自动释放；仅在查询已结束但计数未回落时手动强制释放。',
  submitting: '查询正在提交中，60 秒内会自动转为运行中或自动释放。',

  // 分组规则
  rules: '先按归属确定账号所在租户，再按优先级从小到大匹配该租户的分组规则，命中第一条即生效。',
  ruleConditions: '多个条件需同时满足；同一条件填多个值时满足其一即可。',
  ruleWorkload: '个人账号发起的查询均为人工查询；服务账号按其配置的负载类型计算。',

  // 临时提额
  raiseValues: '仅填写需要调整的项目，留空项保持原上限不变。',

  // 服务账号、入口
  workload: '标识服务账号的业务场景：调度作业（ETL）或智能体（AGENT）。',
  trusted: '受信 Token 不校验来源网段，每次调用均记录审计日志。',
  personRevoke: '使该账号此前签发的 Token 立即失效；重新登录后获取的新 Token 仍可使用。如需长期禁用，请在统一登录系统停用账号。',
  analyticEntry: '允许接入统一查询网关的客户端来源网段（供 Trino 客户端、bd-cli、调度作业和智能体访问）。',
  servingEntry: '（高级选项）供独立在线只读入口接入的服务端应用来源网段。',

  // 平台
  queryCeiling: '包含平台全局默认上限和租户级覆盖（留空继承全局）；资源组配置的更长时限会被截断至生效上限。',
  guardPriority: '匹配优先级：租户 + 数据源 + 负载类型 → 租户 + 数据源 → 租户默认 → 全局规则。',
  other: '未单独配置规则的数据源或负载类型均归入“其余”。',
  guardCap: '若在 DB Proxy 中为该数据源单独设置了单实例并发上限，则以该上限为准。',
  adapterCap: '单个 Proxy 实例同时可运行的查询上限。未单独设置时，直连库按直连库保护规则，Spark 默认 20 个。',
  strategy: '同一 Proxy 组包含多个实例时，新查询的分发方式。',
  catalog: 'Trino 填写实际的 catalog 名称；其他引擎可留空，默认按数据源编号自动生成。',
  permissionName: '同一张表通过 Trino 和 Spark 查询时可填相同权限名，统一维护一份权限。留空则与 catalog 名一致。',
  secret: '连接凭据加密存储，保存后不在页面显示。',
  backstop: '按单个 Trino Engine 生效（不分租户），控制整个 Trino Engine 总上限及业务查询、其他兜底层的最大并发、排队与内存保护上限。Trino 路由组总并发为各 Trino Engine“业务查询”层并发之和。',
  suggested: '按 Trino Engine 可用内存测算：整个 Trino Engine 80%、业务查询 60%、其他 10%。',
  bsConcurrency: '该层同时可运行的最大查询数；填 0 表示仅排队不执行。',
  bsQueued: '排队数达到上限后，新查询将被直接拒绝。',
  bsMemory: '该层最多可使用的 Trino Engine 内存。',
  bsWeight: '各层争抢资源时的权重，数值越大优先级越高。',
  changeLog: '密码、连接凭据等敏感内容不记录在变更日志中。',
};

export function helpText(key: string): string {
  const v = HELP[key];
  return typeof v === 'function' ? v() : (v || '');
}
