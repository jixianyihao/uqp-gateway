import type { GenieContext, GenieMessageItem } from '../../api/lakehouse/analytics';

export type BenchmarkSuite = {
  version: 1;
  scope: string;
  cases: BenchmarkCase[];
  history: BenchmarkRun[];
};
export type BenchmarkCase = {
  id: string;
  question: string;
  context?: GenieContext;
  expected: GenieContext;
  sqlHash: string;
  resultHash: string;
};
export type BenchmarkRun = { at: string; label: string; results: BenchmarkResult[] };
export type BenchmarkResult = {
  id: string;
  status: 'MATCH' | 'DATA_CHANGED' | 'LOGIC_CHANGED' | 'CLARIFY' | 'UNAVAILABLE' | 'TRUNCATED';
  durationMs: number;
};

type Metric = NonNullable<GenieContext['metric']>;
const IDENT = /^[a-z_][a-z0-9_]{0,127}$/;
const MAX_GROUPS = 4;
const metrics: Record<Metric, { column: string; formula: string }> = {
  count: { column: 'total_rows', formula: 'COUNT(*)' },
};

function requireValid(valid: unknown): asserts valid {
  if (!valid) throw new Error('只可收录口径明确、列和值完整可核对的聚合回答。');
}

export async function hashText(text: string): Promise<string> {
  if (!globalThis.crypto?.subtle) throw new Error('请通过 HTTPS 或本机地址打开工作区以生成评测摘要。');
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
}

function validDay(day: unknown): day is string {
  if (typeof day !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(day) || day.startsWith('0000')) return false;
  const value = new Date(day);
  return Number.isFinite(value.getTime()) && value.toISOString().slice(0, 10) === day;
}

// Keep the input of a follow-up separate from the resolved context of its answer.
// Never spread the raw analysis into a file. It can include generated SQL and other private fields.
function orderedContext(input: GenieContext): GenieContext {
  requireValid(input && typeof input === 'object' && !Array.isArray(input));
  const keys = Object.keys(input).sort();
  requireValid(keys.every(key => ['dateColumn', 'from', 'groupBy', 'metric', 'table', 'to'].includes(key)));
  const { table, metric, dateColumn, from, to, groupBy = [] } = input;
  if (table !== undefined) {
    requireValid(typeof table === 'string' && /^[a-z_][a-z0-9_]{0,127}(?:\.[a-z_][a-z0-9_]{0,127}){1,2}$/.test(table));
  }
  if (metric !== undefined) requireValid(typeof metric === 'string' && Object.hasOwn(metrics, metric));
  if (dateColumn !== undefined) requireValid(typeof dateColumn === 'string' && IDENT.test(dateColumn));
  if (from !== undefined || to !== undefined) requireValid(validDay(from) && validDay(to) && from <= to);
  requireValid(Array.isArray(groupBy) && groupBy.length <= MAX_GROUPS && new Set(groupBy).size === groupBy.length
    && groupBy.every(key => typeof key === 'string' && IDENT.test(key)));
  return Object.fromEntries(keys.map(key => [key, key === 'groupBy' ? [...groupBy] : input[key as keyof GenieContext]]));
}

export async function caseId(question: string, context?: GenieContext): Promise<string> {
  requireValid(typeof question === 'string' && question.trim() && question.length <= 2000);
  return hashText(JSON.stringify([question.trim(), orderedContext(context ?? {})]));
}

function compactSql(sql: string): string {
  requireValid(typeof sql === 'string' && sql.length <= 2048);
  return sql.trim().replace(/'(?:''|[^'])*'|"(?:""|[^"])*"|[ \t\r\n]+/g, part => /^[ \t\r\n]/.test(part) ? ' ' : part);
}

// Mirror the deterministic projections of GenieQueryPlanner. A success flag alone
// cannot distinguish a supported aggregate from a detail query or an arbitrary SQL reply.
function approvedSql(context: GenieContext, metric: Metric): string {
  const { table, dateColumn, from, to, groupBy = [] } = context;
  requireValid(table);
  const { column, formula } = metrics[metric];
  const fields = [...groupBy, `${formula} AS ${column}`];
  let sql = `SELECT ${fields.join(', ')} FROM ${table}`;
  if (from) sql += ` WHERE ${dateColumn || 'dt'} BETWEEN DATE '${from}' AND DATE '${to}'`;
  if (groupBy.length) {
    const keys = groupBy.join(', ');
    sql += ` GROUP BY ${keys} ORDER BY ${column} DESC, ${keys} LIMIT 100`;
  }
  return sql;
}

function measure(value: unknown) {
  requireValid(typeof value === 'number' || (typeof value === 'string' && /^\d{1,16}$/.test(value)));
  const n = Number(value);
  requireValid(n >= 0 && Number.isSafeInteger(n));
  return String(value).replace(/^0+(?=\d)/, '');
}

function checkedRows(result: NonNullable<GenieMessageItem['result']>, metric: Metric, groups: string[]) {
  const { columns, rows, rowCount } = result;
  const expected = [...groups, metrics[metric].column];
  requireValid(Array.isArray(columns) && columns.length === expected.length && Array.isArray(rows)
    && rowCount === rows.length && (groups.length ? rowCount <= 100 : rowCount === 1));
  const schema = columns.map(({ name, type }, i) => {
    requireValid(name === expected[i] && typeof type === 'string');
    const kind = type.toLowerCase();
    if (i >= groups.length) requireValid(['int', 'integer', 'bigint'].includes(kind));
    return [name, kind];
  });
  const distinct = new Set<string>();
  const normalized = rows.map(row => {
    requireValid(Array.isArray(row) && row.length === expected.length);
    const dimensions = row.slice(0, -1);
    const key = JSON.stringify(dimensions);
    requireValid(!distinct.has(key));
    distinct.add(key);
    return JSON.stringify([...dimensions, measure(row.at(-1))]);
  });
  normalized.sort();
  return JSON.stringify([schema, normalized]);
}

function truncated(response: GenieMessageItem) {
  const result = response.result;
  return result?.truncated === true || (result && Array.isArray(result.rows) && result.rowCount > result.rows.length);
}

export async function captureBaseline(question: string, context: GenieContext | undefined,
  response: GenieMessageItem): Promise<BenchmarkCase> {
  const { analysis, result } = response;
  requireValid(response.status === 'SUCCEEDED' && response.engineMode === 'SCHEMA_ENGINE' && !response.errorMessage
    && Number.isSafeInteger(response.durationMs) && response.durationMs >= 0
    && response.question === question.trim() && analysis?.context && result);
  if (truncated(response)) throw new Error('回答已截断，无法作为评测基线。');
  requireValid(result.truncated === undefined || result.truncated === false);
  const expected = orderedContext(analysis.context);
  const { metric, groupBy = [] } = expected;
  requireValid(metric && analysis.valueColumn === metrics[metric].column
    && analysis.formula && compactSql(analysis.formula) === metrics[metric].formula);
  const sql = compactSql(response.generatedSql);
  requireValid(sql === approvedSql(expected, metric));
  const input = context === undefined ? undefined : orderedContext(context);
  const data = checkedRows(result, metric, groupBy);
  const [id, sqlHash, resultHash] = await Promise.all([caseId(question, input), hashText(sql), hashText(data)]);
  return { id, question: question.trim(), ...(input && { context: input }), expected, sqlHash, resultHash };
}

export async function compareAnswer(entry: BenchmarkCase, response: GenieMessageItem): Promise<BenchmarkResult> {
  const duration = response?.durationMs;
  const durationMs = Number.isSafeInteger(duration) && duration >= 0 ? duration : 0;
  const outcome = (status: BenchmarkResult['status']) => ({ id: entry.id, status, durationMs });
  if (response?.engineMode !== 'SCHEMA_ENGINE' || response.question !== entry.question) return outcome('UNAVAILABLE');
  if (response.status === 'NEEDS_CLARIFICATION') return outcome('CLARIFY');
  if (response.status !== 'SUCCEEDED') return outcome('UNAVAILABLE');
  if (truncated(response)) return outcome('TRUNCATED');
  try {
    const current = await captureBaseline(entry.question, entry.context, response);
    if (current.id !== entry.id) return outcome('UNAVAILABLE');
    if (current.sqlHash !== entry.sqlHash || JSON.stringify(current.expected) !== JSON.stringify(orderedContext(entry.expected))) {
      return outcome('LOGIC_CHANGED');
    }
    return outcome(current.resultHash === entry.resultHash ? 'MATCH' : 'DATA_CHANGED');
  } catch {
    return outcome('UNAVAILABLE');
  }
}
