import type { GenieContext } from '../../api/lakehouse/analytics';
import { caseId, type BenchmarkSuite } from './genieBenchmark';

const maxBytes = 1024 * 1024;
const digestPattern = /^[0-9a-f]{64}$/;
const tablePattern = /^[a-z_][a-z0-9_]{0,127}(?:\.[a-z_][a-z0-9_]{0,127}){1,2}$/;
const metrics = ['count', 'fingerprint_rate', 'activations', 'top_apps', 'apr'] as const;
const statuses = ['MATCH', 'DATA_CHANGED', 'LOGIC_CHANGED', 'CLARIFY', 'UNAVAILABLE', 'TRUNCATED'] as const;
const sqlText = /```|(?:^|[^a-z0-9_])(?:select|insert|update|delete|alter|create|drop|merge|truncate|grant|revoke|show|describe|explain|call|values)(?![a-z0-9_])/i;

function check(condition: unknown, message = '评测文件结构或字段无效。'): asserts condition {
  if (!condition) throw new Error(message);
}

function checkSize(raw: string) {
  check(typeof raw === 'string' && raw.length <= maxBytes && new TextEncoder().encode(raw).length <= maxBytes,
    '评测文件大小不能超过 1 MiB。');
}

function record(value: unknown, allowed: string[], importing: boolean): Record<string, unknown> {
  check(value && typeof value === 'object' && !Array.isArray(value));
  if (importing) check(Object.keys(value).every(key => allowed.includes(key)), '评测文件包含不支持的字段。');
  return value as Record<string, unknown>;
}

function digest(value: unknown): string {
  check(typeof value === 'string' && digestPattern.test(value), '评测文件中的标识或摘要无效。');
  return value;
}

export function validateBenchmarkText(value: string, question = false): string {
  check(typeof value === 'string' && value.trim() && value.length <= (question ? 2000 : 48),
    question ? '问题须为 1 至 2000 个字符。' : '评测标签须为 1 至 48 个字符。');
  const printable = question ? value.replace(/[\r\n\t]/g, ' ') : value;
  check(!/[\p{Cc}\p{Cf}\p{Cs}]/u.test(printable) && !sqlText.test(printable.normalize('NFKC')),
    '问题和标签只能是普通文本，请移除 SQL、代码块和控制字符。');
  return value;
}

function day(value: unknown): value is string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value) || value.startsWith('0000')) return false;
  const ms = Date.parse(value);
  return Number.isFinite(ms) && new Date(ms).toISOString().slice(0, 10) === value;
}

function context(value: unknown, importing: boolean, expected: boolean): GenieContext {
  const raw = record(value, ['table', 'metric', 'brand', 'groupBy', 'from', 'to'], importing);
  const out: GenieContext = {};
  if (expected || raw.table !== undefined) {
    check(typeof raw.table === 'string' && tablePattern.test(raw.table), '请使用完整的问数表名。');
    out.table = raw.table;
  }
  const table = out.table?.split('.').at(-1);
  if (expected || raw.metric !== undefined) {
    const metric = metrics.find(item => item === raw.metric);
    check(metric, '不支持该评测指标。');
    out.metric = metric;
    if (metric === 'fingerprint_rate' && table) check(table.includes('fingerprint'));
    if (metric === 'activations' && table) check(table === 'device_activation');
    if ((metric === 'top_apps' || metric === 'apr') && table) check(table === 'app_weekly');
  }
  if (raw.brand !== undefined) {
    check(out.metric === 'activations' && raw.brand === 'oppo');
    out.brand = raw.brand;
  }
  // A clarification may not have dates yet. A completed rate, ranking or activation query must have both.
  if ((expected && out.metric !== 'count') || raw.from !== undefined || raw.to !== undefined) {
    check(day(raw.from) && day(raw.to) && raw.from <= raw.to, '评测的起止日期无效。');
    out.from = raw.from;
    out.to = raw.to;
  }
  if (raw.groupBy !== undefined) {
    const groups = raw.groupBy;
    const weekly = table === 'app_weekly' || out.metric === 'apr' || out.metric === 'top_apps';
    const allowed = weekly ? ['os_build', 'app'] : out.metric === 'activations' ? ['model', 'dt']
      : table || out.metric === 'fingerprint_rate' ? ['model', 'dt', 'os_build'] : ['model', 'dt', 'os_build', 'app'];
    check(Array.isArray(groups) && groups.length <= allowed.length && new Set(groups).size === groups.length &&
      groups.every(key => typeof key === 'string' && allowed.includes(key)), '评测分组无效或重复。');
    out.groupBy = [...groups];
  }
  if (out.metric === 'top_apps' && (table || out.groupBy?.length)) {
    check(out.groupBy?.length === 1 && out.groupBy[0] === 'app', '应用排行只能按应用分组。');
  }
  return out;
}

// Project every nested object explicitly. Never serialize server messages, generated SQL or result rows.
function project(value: unknown, importing: boolean): BenchmarkSuite {
  const raw = record(value, ['version', 'scope', 'cases', 'history'], importing);
  check(raw.version === 1, '仅支持版本 1 的评测文件。');
  const scope = digest(raw.scope);
  check(Array.isArray(raw.cases) && raw.cases.length >= 1 && raw.cases.length <= 20, '评测文件须包含 1 至 20 个问题。');
  check(Array.isArray(raw.history) && raw.history.length <= 20, '最多保留 20 次评测记录。');
  const ids = new Set<string>();
  const cases = raw.cases.map((value: unknown) => {
    const item = record(value, ['id', 'question', 'context', 'expected', 'sqlHash', 'resultHash'], importing);
    const id = digest(item.id);
    check(typeof item.question === 'string');
    check(!ids.has(id), '评测问题重复。');
    ids.add(id);
    return {
      id, question: validateBenchmarkText(item.question, true),
      ...(item.context === undefined ? {} : { context: context(item.context, importing, false) }),
      expected: context(item.expected, importing, true),
      sqlHash: digest(item.sqlHash), resultHash: digest(item.resultHash),
    };
  });
  const history = raw.history.map((value: unknown) => {
    const run = record(value, ['at', 'label', 'results'], importing);
    check(typeof run.label === 'string');
    const at = run.at;
    check(typeof at === 'string' && /^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d{1,3})?Z$/.test(at)
      && day(at.slice(0, 10)), '评测时间无效。');
    check(Array.isArray(run.results) && run.results.length > 0 && run.results.length <= cases.length);
    const seen = new Set<string>();
    const results = run.results.map((value: unknown) => {
      const result = record(value, ['id', 'status', 'durationMs'], importing);
      const id = digest(result.id);
      check(ids.has(id) && !seen.has(id), '评测记录包含未知或重复的问题。');
      seen.add(id);
      const status = statuses.find(item => item === result.status);
      const durationMs = result.durationMs;
      check(status && typeof durationMs === 'number' && Number.isSafeInteger(durationMs) && durationMs >= 0);
      return { id, status, durationMs };
    });
    return { at, label: validateBenchmarkText(run.label), results };
  });
  return { version: 1, scope, cases, history };
}

export async function parseBenchmarkFile(raw: string, scope: string): Promise<BenchmarkSuite> {
  checkSize(raw);
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    throw new Error('无法解析评测文件，请选择有效的 JSON。');
  }
  const suite = project(value, true);
  check(suite.scope === scope, '评测文件与当前账号、租户或问数空间不匹配。');
  for (const entry of suite.cases) {
    check(await caseId(entry.question, entry.context) === entry.id, '评测问题或上下文与标识不一致。');
  }
  return suite;
}

export function serializeBenchmarkFile(suite: BenchmarkSuite): string {
  const raw = JSON.stringify(project(suite, false), null, 2);
  checkSize(raw);
  return raw;
}
