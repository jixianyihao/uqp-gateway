// 概念说明：每个概念只在这里写一次，页面上用“?”按钮引用（components/Tip.tsx）。
import { useAppStore } from '../store/appStore';

export const SPARK_CONNECT_LIMIT = '交互式 Spark 并发上限取租户常驻配额和 Workspace 配置上限中的较小值。';
export const SPARK_OVERRIDE_NOTE = 'Spark 临时提额仅作登记，不改变 Workspace 的实际并发上限。';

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
  defaultGroup: '未命中任何分组规则的 Trino 查询进入该默认资源组。',

  // 资源组、用量
  concurrency:
    `查询网关只接收 Trino 查询，按资源组控制并发。${SPARK_CONNECT_LIMIT}`,
  usageLimits: () => `今日和近 7 天的用量仅统计 Trino 累计 CPU 时长，按${zone()}自然日切分。Spark Connect 当前并发占位可在 Workspace 作业页查看。`,
  queryLimits: 'Trino 查询超出上限后终止。运行时长留空时沿用租户或平台上限，其余留空表示不限。',
  sparkPool: '这里显示 Spark Engine 的登记容量。Workspace 单独设置 Spark Connect 并发上限。Airflow 3.4.1 托管的 Spark 批处理通过企业执行器按需申请 Kubernetes 资源。',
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
  analyticEntry: '允许向 Trino 查询网关提交查询的客户端来源网段，适用于 Trino 客户端、Workspace、bd-cli、调度作业和智能体。',
  servingEntry: '入口网段控制 Trino 查询网关的访问范围。Workspace 单独配置 Spark Connect 连接。',

  // 平台
  queryCeiling: 'Trino 查询运行时长优先使用租户上限，留空时沿用平台默认值。资源组可进一步缩短时限。',
  guardPriority: 'Trino 查询优先采用租户上限，租户未设置时采用全局默认值。',
  other: '未单独配置规则的数据源或负载类型均归入“其余”。',
  guardCap: '通过 Trino Catalog 查询外部数据时，Trino 查询限额和数据源自身的限制均生效。',
  adapterCap: 'Trino 并发由查询网关与 Trino Engine 控制。交互式 Spark 并发由 Workspace 结合租户配额控制。',
  strategy: 'Trino 路由策略决定网关如何从租户可用的 Trino Engine 中选择查询目标。',
  catalog: '填写已接入 Trino 的 Catalog 名称。在控制台登记数据源不会自动安装连接器。',
  permissionName: 'Trino 和 Spark 访问同一张表时，须将目录映射到同一企业权限标识。',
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
