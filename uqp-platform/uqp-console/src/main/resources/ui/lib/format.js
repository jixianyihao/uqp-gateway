// 数字、时长、字节、时间的显示，以及枚举值的中文名。

export const WORKLOAD_LABEL = {
  ADHOC: '人工查询',
  ETL: '调度作业',
  AGENT: '智能体',
  SERVING: '网站',
  CONSOLE: '控制台',
};
export const WORKLOAD_OPTIONS = ['ADHOC', 'ETL', 'AGENT', 'SERVING'].map((v) => ({ value: v, label: WORKLOAD_LABEL[v] }));
/** 服务账号能选的负载类型：分析入口收调度作业和智能体，网站入口收网站（人工查询只属于人）。 */
export const SERVICE_WORKLOAD_OPTIONS = ['ETL', 'AGENT', 'SERVING'].map((v) => ({ value: v, label: WORKLOAD_LABEL[v] }));

export const ENGINE_LABEL = { TRINO: 'Trino', SPARK: 'Spark', MYSQL: 'MySQL', CLICKHOUSE: 'ClickHouse', DORIS: 'Doris' };
export const ENGINE_OPTIONS = Object.entries(ENGINE_LABEL).map(([value, label]) => ({ value, label }));
export const isTenantConcurrency = (override) => override?.resourceGroup == null && override?.extraConcurrency != null;
export function overrideAudience(override) {
  if (override.account) return `账号 ${override.account}`;
  return isTenantConcurrency(override) ? '全租户共享' : '全组';
}
/** 经 Adapter 接入、受护库规则约束的扩展库引擎。 */
export const DB_ENGINES = ['MYSQL', 'CLICKHOUSE', 'DORIS'];

export const ENTRY_LABEL = { analytic: '分析入口', serving: '网站入口' };
export const LEVEL_LABEL = { standard: '普通', trusted: '受信' };
export const STATUS_LABEL = { ACTIVE: '启用', INACTIVE: '停用', DISABLED: '停用' };
export const STRATEGY_LABEL = { ROUND_ROBIN: '轮流分配', RANDOM: '随机分配' };
/** Adapter 组能选的分配方式：网关只实现了这两种，别的值会让网关停用这个组。 */
export const ADAPTER_STRATEGY_OPTIONS = ['ROUND_ROBIN', 'RANDOM'].map((v) => ({ value: v, label: STRATEGY_LABEL[v] }));
export const KIND_LABEL = { DB: '扩展库', SPARK: 'Spark' };
export const METER_LABEL = { cpu: 'Trino CPU', spark: 'Spark' };
export const OWNER_TYPE_LABEL = {
  TEAM: '团队',
  PERSON: '个人',
  APP: '应用',
  PIPELINE: '数据管道',
  AGENT: '智能体',
  PLATFORM: '平台',
};

/** 取枚举值的中文名；不认识的值原样显示。 */
export function label(map, v) {
  if (v === null || v === undefined || v === '') return '—';
  const s = String(v);
  return map[s] ?? map[s.toUpperCase()] ?? s;
}

const pad = (n) => String(n).padStart(2, '0');

export function fmtNum(n) {
  if (n === null || n === undefined || n === '') return '—';
  const x = Number(n);
  return Number.isFinite(x) ? x.toLocaleString('zh-CN') : String(n);
}

export function fmtCount(n) {
  return n === null || n === undefined ? '—' : `${fmtNum(n)} 个`;
}

const DURATION_UNITS = [[86400, '天'], [3600, '小时'], [60, '分钟'], [1, '秒']];

/** 秒数 → “1 小时 20 分钟”，最多取两个最大的单位。 */
export function fmtSec(sec, maxParts = 2) {
  if (sec === null || sec === undefined || sec === '') return '—';
  let s = Math.round(Number(sec));
  if (!Number.isFinite(s)) return String(sec);
  if (s === 0) return '0 秒';
  const neg = s < 0;
  s = Math.abs(s);
  const parts = [];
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
export function fmtMs(ms) {
  if (ms === null || ms === undefined || ms === '') return '—';
  const x = Number(ms);
  if (!Number.isFinite(x)) return String(ms);
  if (x === 0) return '0 秒';
  if (Math.abs(x) < 1000) return `${Math.round(x)} 毫秒`;
  return fmtSec(x / 1000);
}

const BYTE_UNITS = [[1024 ** 4, 'TiB'], [1024 ** 3, 'GiB'], [1024 ** 2, 'MiB'], [1024, 'KiB']];

export function fmtBytes(b) {
  if (b === null || b === undefined || b === '') return '—';
  const x = Number(b);
  if (!Number.isFinite(x)) return String(b);
  for (const [size, name] of BYTE_UNITS) {
    if (Math.abs(x) >= size) return `${Math.round((x / size) * 100) / 100} ${name}`;
  }
  return `${x} 字节`;
}

/** 用量上限（秒）：空 = 不限；0 = 新查询全部拒绝。 */
export function fmtLimitSec(v) {
  if (v === null || v === undefined) return '不限';
  return Number(v) === 0 ? '0（拒绝新查询）' : fmtSec(v);
}

/** 租户配额：0 表示这种引擎不能用。 */
export function fmtQuota(v) {
  if (v === null || v === undefined || v === '') return '—';
  return Number(v) === 0 ? '0（不能用）' : fmtCount(v);
}

/** 并发上限：空或 0 都是不限（网关只在大于 0 时才检查并发）。 */
export function fmtConcLimit(v) {
  if (v === null || v === undefined || Number(v) === 0) return '不限';
  return fmtCount(v);
}

export function toDate(v) {
  if (v === null || v === undefined || v === '') return null;
  const d = v instanceof Date ? v : new Date(v);
  return Number.isNaN(d.getTime()) ? null : d;
}

/** 表格里的时间：今年的省略年份。 */
export function fmtDateTime(v, { seconds = false } = {}) {
  const d = toDate(v);
  if (!d) return '—';
  const now = new Date();
  const day = `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  const date = d.getFullYear() === now.getFullYear() ? day : `${d.getFullYear()}-${day}`;
  return `${date} ${pad(d.getHours())}:${pad(d.getMinutes())}${seconds ? `:${pad(d.getSeconds())}` : ''}`;
}

/** 完整时间，放在 title 里。 */
export function fmtFull(v) {
  const d = toDate(v);
  if (!d) return '';
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 句子里的时刻：今天只写 HH:mm，否则带上日期。 */
export function fmtClock(v) {
  const d = toDate(v);
  if (!d) return '—';
  const t = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  return d.toDateString() === new Date().toDateString() ? t : `${d.getMonth() + 1}月${d.getDate()}日 ${t}`;
}

export function fmtTimeOfDay(v) {
  const d = toDate(v) || new Date();
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 距某个时刻还剩多久。 */
export function fmtLeft(v) {
  const d = toDate(v);
  if (!d) return '—';
  const s = Math.round((d.getTime() - Date.now()) / 1000);
  return s <= 0 ? '已结束' : `还剩 ${fmtSec(s)}`;
}

/** 操作人：控制台自己写的记成“系统”，脚本用内部 token 调用的记成“脚本”。 */
export function fmtOperator(op) {
  if (!op || op === 'unknown' || op === '-') return '—';
  if (op === 'uqp-console') return '系统';
  if (op === 'console-api' || op === 'internal-token' || String(op).startsWith('internal-')) return '脚本';
  return String(op);
}

/** 用中文顿号连接。 */
export function joinList(items, empty = '无') {
  const list = (items || []).filter((x) => x !== null && x !== undefined && x !== '');
  return list.length ? list.join('、') : empty;
}
