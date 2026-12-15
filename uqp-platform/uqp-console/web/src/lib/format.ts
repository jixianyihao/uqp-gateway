// 数字、时长、字节、时间的显示，以及枚举值的中文名。

export const WORKLOAD_LABEL: Record<string, string> = {
  ADHOC: '人工查询',
  ETL: '调度作业',
  AGENT: '智能体',
  SERVING: '在线服务',
  CONSOLE: '控制台',
};

export const CORE_WORKLOAD_OPTIONS = ['ADHOC', 'ETL', 'AGENT'].map((v) => ({
  value: v,
  label: WORKLOAD_LABEL[v],
}));

export const WORKLOAD_OPTIONS = ['ADHOC', 'ETL', 'AGENT', 'SERVING'].map((v) => ({
  value: v,
  label: WORKLOAD_LABEL[v],
}));

/** 服务账号默认可选负载类型：调度作业与智能体（独立在线服务收口于高级选项）。 */
export const CORE_SERVICE_WORKLOAD_OPTIONS = ['ETL', 'AGENT'].map((v) => ({
  value: v,
  label: WORKLOAD_LABEL[v],
}));

/** 全部服务账号负载类型（含高级选项中的在线服务）。 */
export const SERVICE_WORKLOAD_OPTIONS = ['ETL', 'AGENT', 'SERVING'].map((v) => ({
  value: v,
  label: WORKLOAD_LABEL[v],
}));

export const ENGINE_LABEL: Record<string, string> = {
  TRINO: 'Trino',
  SPARK: 'Spark',
  MYSQL: 'MySQL',
  CLICKHOUSE: 'ClickHouse',
  DORIS: 'Doris',
};
export const ENGINE_OPTIONS = Object.entries(ENGINE_LABEL).map(([value, lbl]) => ({ value, label: lbl }));

export function isTenantConcurrency(override?: { resourceGroup?: string | null; extraConcurrency?: number | null } | null): boolean {
  return override?.resourceGroup == null && override?.extraConcurrency != null;
}

export function overrideAudience(override: { account?: string | null; resourceGroup?: string | null; extraConcurrency?: number | null }): string {
  if (override.account) return `账号 ${override.account}`;
  return isTenantConcurrency(override) ? '全租户共享' : '全组';
}

export const ENTRY_LABEL: Record<string, string> = { analytic: '分析入口', serving: '在线入口' };
export const LEVEL_LABEL: Record<string, string> = { standard: '普通', trusted: '受信' };
export const STATUS_LABEL: Record<string, string> = { ACTIVE: '启用', INACTIVE: '停用', DISABLED: '停用' };
export const STRATEGY_LABEL: Record<string, string> = { ROUND_ROBIN: '轮询', RANDOM: '随机' };
/** Historical audit values only. These are not available execution paths. */
export const KIND_LABEL: Record<string, string> = { DB: '历史数据库代理', SPARK: '历史 Spark 代理' };
export const METER_LABEL: Record<string, string> = { cpu: 'Trino CPU', spark: 'Spark' };
export const VIP_LABEL: Record<string, string> = { NONE: '普通', P0: 'VIP P0', P1: 'VIP P1', P2: 'VIP P2' };
export const ISOLATION_LABEL: Record<string, string> = { SHARED: '共享', VIP_ELASTIC: '共享（旧标签）', DEDICATED: '独占' };
export const ISO_DIM_LABEL: Record<string, string> = {
  gatewayAnalytic: '查询网关',
  gatewayServing: '在线网关',
  trino: 'Trino Engine',
  spark: 'Spark Engine',
  dbAnalytic: '历史数据库分析入口',
  dbServing: '历史数据库在线入口',
};
export const ROUTING_MODE_LABEL: Record<string, string> = {
  OFF: '静态路由',
  SHADOW: '影子对比',
  CANARY: '灰度切流',
  ACTIVE: '全量生效',
};
export const SCALE_ENGINE_LABEL: Record<string, string> = {
  TRINO: 'Trino Engine',
  SPARK: 'Spark Engine',
  DB_ADAPTER: '历史数据库代理',
};
export const TARGET_LABEL: Record<string, string> = {
  tenant: '租户',
  'tenant-member': '租户归属',
  'tenant-gateway': '独占网关',
  'resource-group': '资源组',
  rule: '分组规则',
  'quota-override': '临时提额',
  'spark-pool': 'Spark Engine',
  'guard-rule': '历史直连库保护规则',
  'adapter-cap': '历史实例并发上限',
  'adapter-group': '历史代理组',
  usage: '用量',
  slot: '并发计数',
  query: '查询',
  'service-account': '服务账号',
  token: 'Token',
  'serving-grant': '在线服务数据源',
  'person-revocation': '按人吊销',
  'allowed-network': '入口允许网段',
  datasource: '数据源',
  'trino-backend': 'Trino Engine',
  'trino-backstop': 'Trino Engine 保护上限',
  'trino-routing-policy': 'Trino 路由策略',
  'approval-request': '审批申请',
  'query-ceiling': '全局单查询上限',
  'tenant-query-ceiling': '租户单查询上限',
};
export const ACTION_LABEL: Record<string, string> = {
  CREATE: '新建',
  UPDATE: '修改',
  DELETE: '删除',
  ISSUE: '签发',
  REVOKE: '吊销',
  USAGE_RESET: '用量清零',
  SLOT_RELEASE: '强制释放并发',
  QUERY_CANCEL: '终止查询',
  ACTIVATE: '启用',
  DEACTIVATE: '停用',
  SET_SECRET: '设置连接凭据',
  RESTORE: '回滚变更',
  APPLY: '写入 Trino Engine',
  SUBMIT: '提交申请',
  APPROVE: '审批通过',
  DELIVER: '标记已交付',
  REJECT: '审批驳回',
  CANCEL: '撤回申请',
};
export const OWNER_TYPE_LABEL: Record<string, string> = {
  TEAM: '团队',
  PERSON: '个人',
  APP: '应用',
  PIPELINE: '数据管道',
  AGENT: '智能体',
  PLATFORM: '平台',
};

/** 终止查询和释放并发占位各有独立的确认结果。 */
export function fmtQueryCancellation(body: Record<string, unknown>): string | null {
  if (body.code === 'SLOT_RELEASE_UNCONFIRMED' && body.backendCanceled === true) {
    return 'Trino 查询已取消，并发占位释放结果未确认';
  }
  if (body.code === 'CANCEL_UNCONFIRMED') {
    return body.backendError ? `终止结果未确认（${String(body.backendError)}）` : '终止结果未确认';
  }
  if (body.code === 'QUERY_ALREADY_FINISHED') return '查询已结束，未确认由取消操作终止';
  if (typeof body.backendCanceled !== 'boolean') return null;
  if (typeof body.message === 'string' && body.message) return body.message;
  return body.backendCanceled ? 'Trino 查询已取消' : '终止结果未确认';
}

/** 取枚举值的中文名；不认识的值原样显示。 */
export function label(map: Record<string, string>, v: unknown): string {
  if (v === null || v === undefined || v === '') return '—';
  const s = String(v);
  return map[s] ?? map[s.toUpperCase()] ?? s;
}

const pad = (n: number): string => String(n).padStart(2, '0');

export function fmtNum(n: unknown): string {
  if (n === null || n === undefined || n === '') return '—';
  const x = Number(n);
  return Number.isFinite(x) ? x.toLocaleString('zh-CN') : String(n);
}

export function fmtCount(n: unknown): string {
  return n === null || n === undefined ? '—' : `${fmtNum(n)} 个`;
}

const DURATION_UNITS: ReadonlyArray<[number, string]> = [
  [86400, '天'],
  [3600, '小时'],
  [60, '分钟'],
  [1, '秒'],
];

/** 秒数 → “1 小时 20 分钟”，最多取两个最大的单位。 */
export function fmtSec(sec: unknown, maxParts = 2): string {
  if (sec === null || sec === undefined || sec === '') return '—';
  let s = Math.round(Number(sec));
  if (!Number.isFinite(s)) return String(sec);
  if (s === 0) return '0 秒';
  const neg = s < 0;
  s = Math.abs(s);
  const parts: string[] = [];
  for (const [size, name] of DURATION_UNITS) {
    if (parts.length >= maxParts) break;
    if (s >= size) {
      const q = Math.floor(s / size);
      s -= q * size;
      parts.push(`${q} ${name}`);
    }
  }
  return (neg ? '-' : '') + parts.join(' ');
}

/** 毫秒 → 人能读的时长（用量用毫秒记）。 */
export function fmtMs(ms: unknown): string {
  if (ms === null || ms === undefined || ms === '') return '—';
  const x = Number(ms);
  if (!Number.isFinite(x)) return String(ms);
  if (x === 0) return '0 秒';
  if (Math.abs(x) < 1000) return `${Math.round(x)} 毫秒`;
  return fmtSec(x / 1000);
}

const BYTE_UNITS: ReadonlyArray<[number, string]> = [
  [1024 ** 4, 'TiB'],
  [1024 ** 3, 'GiB'],
  [1024 ** 2, 'MiB'],
  [1024, 'KiB'],
];

export function fmtBytes(b: unknown): string {
  if (b === null || b === undefined || b === '') return '—';
  const x = Number(b);
  if (!Number.isFinite(x)) return String(b);
  for (const [size, name] of BYTE_UNITS) {
    if (Math.abs(x) >= size) return `${Math.round((x / size) * 100) / 100} ${name}`;
  }
  return `${x} 字节`;
}

/** 用量上限（秒）：空 = 不限；0 = 新查询全部拒绝。 */
export function fmtLimitSec(v: unknown): string {
  if (v === null || v === undefined) return '不限';
  return Number(v) === 0 ? '0（拒绝新查询）' : fmtSec(v);
}

/** 租户配额：0 表示该引擎不可用。 */
export function fmtQuota(v: unknown): string {
  if (v === null || v === undefined || v === '') return '—';
  return Number(v) === 0 ? '0（不可用）' : fmtCount(v);
}

/** 并发上限：空或 0 都是不限（网关只在大于 0 时才检查并发）。 */
export function fmtConcLimit(v: unknown): string {
  if (v === null || v === undefined || Number(v) === 0) return '不限';
  return fmtCount(v);
}

export function toDate(v: unknown): Date | null {
  if (v === null || v === undefined || v === '') return null;
  const d = v instanceof Date ? v : new Date(v as string | number);
  return Number.isNaN(d.getTime()) ? null : d;
}

/** 表格里的时间：今年的省略年份。 */
export function fmtDateTime(v: unknown, { seconds = false } = {}): string {
  const d = toDate(v);
  if (!d) return '—';
  const now = new Date();
  const day = `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  const date = d.getFullYear() === now.getFullYear() ? day : `${d.getFullYear()}-${day}`;
  return `${date} ${pad(d.getHours())}:${pad(d.getMinutes())}${seconds ? `:${pad(d.getSeconds())}` : ''}`;
}

/** 完整时间，放在 title 里。 */
export function fmtFull(v: unknown): string {
  const d = toDate(v);
  if (!d) return '';
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 句子里的时刻：今天只写 HH:mm，否则带上日期。 */
export function fmtClock(v: unknown): string {
  const d = toDate(v);
  if (!d) return '—';
  const t = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  return d.toDateString() === new Date().toDateString() ? t : `${d.getMonth() + 1}月${d.getDate()}日 ${t}`;
}

export function fmtTimeOfDay(v?: unknown): string {
  const d = toDate(v) || new Date();
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 距某个时刻还剩多久。 */
export function fmtLeft(v: unknown): string {
  const d = toDate(v);
  if (!d) return '—';
  const s = Math.round((d.getTime() - Date.now()) / 1000);
  return s <= 0 ? '已结束' : `还剩 ${fmtSec(s)}`;
}

/** 操作人：控制台自身写入记为“系统”，脚本使用内部 Token 调用记为“脚本”。 */
export function fmtOperator(op: unknown): string {
  if (!op || op === 'unknown' || op === '-') return '—';
  if (op === 'uqp-console') return '系统';
  if (op === 'console-api' || op === 'internal-token' || String(op).startsWith('internal-')) return '脚本';
  return String(op);
}

/** 用中文顿号连接。 */
export function joinList(items: ReadonlyArray<unknown> | null | undefined, empty = '无'): string {
  const list = (items || []).filter((x) => x !== null && x !== undefined && x !== '');
  return list.length ? list.join('、') : empty;
}
