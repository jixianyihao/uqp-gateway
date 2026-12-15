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
const metrics: Record<Metric, { column: string; formula: string; dimensions: string[] }> = {
  count: { column: 'total_rows', formula: 'COUNT(*)', dimensions: ['dt', 'model', 'os_build', 'app'] },
  fingerprint_rate: {
    column: 'pct', formula: 'SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)',
    dimensions: ['dt', 'model', 'os_build'],
  },
  activations: { column: 'activated', formula: 'COUNT(DISTINCT device_key)', dimensions: ['dt', 'model'] },
  top_apps: { column: 'active', formula: 'COUNT(DISTINCT device_key)', dimensions: ['app'] },
  apr: {
    column: 'affected_pct', dimensions: ['os_build', 'app'],
    formula: 'ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / NULLIF(COUNT(DISTINCT device_key), 0), 2)',
  },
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
  requireValid(keys.every(key => ['brand', 'from', 'groupBy', 'metric', 'table', 'to'].includes(key)));
  const { table, metric, brand, from, to, groupBy = [] } = input;
  if (table !== undefined) {
    requireValid(typeof table === 'string' && /^[a-z_][a-z0-9_]{0,127}(?:\.[a-z_][a-z0-9_]{0,127}){1,2}$/.test(table));
  }
  if (metric !== undefined) requireValid(typeof metric === 'string' && Object.hasOwn(metrics, metric));
  if (brand !== undefined) requireValid(metric === 'activations' && brand === 'oppo');
  if (from !== undefined || to !== undefined) requireValid(validDay(from) && validDay(to) && from <= to);
  const allowed = metrics[metric ?? 'count'].dimensions;
  requireValid(Array.isArray(groupBy) && groupBy.length <= allowed.length && new Set(groupBy).size === groupBy.length
    && groupBy.every(key => allowed.includes(key)));
  return Object.fromEntries(keys.map(key => [key, key === 'groupBy' ? [...groupBy] : input[key as keyof GenieContext]]));
}

export async function caseId(question: string, context?: GenieContext): Promise<string> {
  requireValid(typeof question === 'string' && question.trim() && question.length <= 2000);
  return hashText(JSON.stringify([question.trim(), orderedContext(context ?? {})]));
}

function compactSql(sql: string): string {
  requireValid(typeof sql === 'string' && sql.length <= 2048);
  // In particular the space inside LIKE 'oppo %' is part of the business rule.
  return sql.trim().replace(/'(?:''|[^'])*'|"(?:""|[^"])*"|[ \t\r\n]+/g, part => /^[ \t\r\n]/.test(part) ? ' ' : part);
}

// Mirror the deterministic projections of GenieQueryPlanner. A success flag alone
// cannot distinguish a supported aggregate from a detail query or an arbitrary SQL reply.
function approvedSql(context: GenieContext, metric: Metric): string {
  const { table, brand, from, to, groupBy = [] } = context;
  requireValid(table && (metric === 'count' || from));
  const name = table.split('.').at(-1)!;
  const weekly = name === 'app_weekly';
  if (metric === 'fingerprint_rate') requireValid(name.includes('fingerprint'));
  if (metric === 'activations') requireValid(name === 'device_activation');
  if (metric === 'apr' || metric === 'top_apps') requireValid(weekly);
  if (metric === 'top_apps') requireValid(groupBy.length === 1 && groupBy[0] === 'app');
  requireValid(groupBy.every(key => weekly ? ['app', 'os_build'].includes(key) : key !== 'app'));

  const { column, formula } = metrics[metric];
  const fields = [...groupBy, `${formula} AS ${column}`];
  let sql = `SELECT ${fields.join(', ')} FROM ${table}`;
  const filters = [];
  if (metric === 'activations') {
    const filter = "LOWER(model) LIKE 'oppo %'";
    filters.push(`launch_date = (SELECT MAX(launch_date) FROM ${table}${brand ? ' WHERE ' + filter : ''})`);
    if (brand) filters.push(filter);
  }
  if (from) filters.push(`${weekly ? 'week_end' : 'dt'} BETWEEN DATE '${from}' AND DATE '${to}'`);
  if (filters.length) sql += ' WHERE ' + filters.join(' AND ');
  if (groupBy.length) {
    const keys = groupBy.join(', ');
    let order = `${column} DESC`;
    if (metric === 'activations' || metric === 'top_apps') order += ', ' + keys;
    if (metric === 'apr') order = keys;
    sql += ` GROUP BY ${keys} ORDER BY ${order} LIMIT ${metric === 'top_apps' ? 5 : 100}`;
  }
  return sql;
}

function measure(value: unknown, percentage: boolean) {
  if (value === null && percentage) return null;
  const numeric = percentage ? /^\d{1,38}(?:\.\d{1,38})?$/ : /^\d{1,16}$/;
  requireValid(typeof value === 'number' || (typeof value === 'string' && numeric.test(value)));
  const n = Number(value);
  requireValid(n >= 0 && (percentage ? n <= 100 : Number.isSafeInteger(n)));
  // Preserve exact decimal text from Trino. Do not round it through a JS double for the digest.
  return String(value).replace(/^0+(?=\d)/, '').replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '');
}

function checkedRows(result: NonNullable<GenieMessageItem['result']>, metric: Metric, groups: string[]) {
  const { columns, rows, rowCount } = result;
  const percentage = metric === 'apr' || metric === 'fingerprint_rate';
  const expected = [...groups, metrics[metric].column];
  requireValid(Array.isArray(columns) && columns.length === expected.length && Array.isArray(rows)
    && rowCount === rows.length && (groups.length ? rowCount <= (metric === 'top_apps' ? 5 : 100) : rowCount === 1));
  const schema = columns.map(({ name, type }, i) => {
    requireValid(name === expected[i] && typeof type === 'string');
    const kind = type.toLowerCase();
    if (i < groups.length) requireValid(name === 'dt' ? kind === 'date' : ['varchar', 'string'].includes(kind));
    else requireValid(percentage ? /^(?:double|decimal(?:\(\d+,\s*\d+\))?)$/.test(kind) : ['int', 'bigint'].includes(kind));
    return [name, kind];
  });
  const distinct = new Set<string>();
  const normalized = rows.map(row => {
    requireValid(Array.isArray(row) && row.length === expected.length);
    const dimensions = row.slice(0, -1);
    dimensions.forEach((value, i) => {
      if (value !== null) requireValid(groups[i] === 'dt' ? validDay(value) : typeof value === 'string');
    });
    const key = JSON.stringify(dimensions);
    requireValid(!distinct.has(key));
    distinct.add(key);
    return JSON.stringify([...dimensions, measure(row.at(-1), percentage)]);
  });
  if (metric !== 'top_apps') normalized.sort();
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
