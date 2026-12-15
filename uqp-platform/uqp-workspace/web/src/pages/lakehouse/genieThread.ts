import type { GenieMessageItem, GenieContext, GenieSpaceItem } from '../../api/lakehouse/analytics';

export const metricLabels = {
  activations: '最新上市产品激活量',
  fingerprint_rate: '指纹解锁率',
  top_apps: '应用活跃设备数 Top 5',
  apr: 'APR 异常设备占比',
  count: '记录数',
} satisfies Record<NonNullable<GenieContext['metric']>, string>;

const dimensions = new Map([
  ['model', '机型'], ['os_build', '系统版本'], ['dt', '日期'], ['app', '应用'], ['week_end', '周结束日'],
]);
export const dimensionLabel = (name: string) => dimensions.get(name.toLowerCase()) ?? name;
export const usesWeekEnd = ({ metric, table }: GenieContext) =>
  metric === 'top_apps' || metric === 'apr' || (metric === 'count' && table?.split('.').at(-1) === 'app_weekly');

export type Turn = {
  id: number;
  question: string;
  context?: GenieContext;
  response?: GenieMessageItem;
  failure?: string;
};

export type Thread = {
  turns: Turn[];
  confirmed?: GenieContext;
  clarification?: GenieContext;
};

export function completeTurn(thread: Thread, id: number, spaceId: string, response: GenieMessageItem): Thread {
  if (response.spaceId !== spaceId) throw new Error('问数结果属于另一个空间，已忽略');
  const last = thread.turns.at(-1);
  if (last?.id !== id || last.response || last.failure) return thread;
  const next: Thread = { ...thread, turns: [...thread.turns.slice(0, -1), { ...last, response }] };
  if (response.status === 'SUCCEEDED') {
    next.confirmed = response.analysis?.context;
    next.clarification = undefined;
  } else if (response.status === 'NEEDS_CLARIFICATION') {
    next.clarification = response.analysis?.context ?? {};
  } else {
    next.clarification = undefined;
  }
  return next;
}

export function contextTags(context?: GenieContext) {
  if (!context) return [];
  const { table, metric, from, to, groupBy } = context;
  const days = from && to && from !== to ? `${from} 至 ${to}` : from || to;
  return [
    metric ? metricLabels[metric] : '',
    metric === 'activations' && context.brand === 'oppo' ? 'OPPO' : '',
    usesWeekEnd(context) && days ? `周结束日 ${days}` : days,
    groupBy?.map(dimensionLabel).join('、'),
    table,
  ].filter((s): s is string => Boolean(s));
}

export type Starter = { question: string; title?: string; detail?: string };
const suggestions = [
  { table: 'device_activation', metric: 'activations', detail: '按机型去重设备',
    question: ' OPPO 最新上市产品的激活量，按机型统计' },
  { table: 'fold_fingerprint', metric: 'fingerprint_rate', detail: '按机型和版本比较',
    question: '折叠屏指纹解锁率，按机型和版本统计' },
  { table: 'app_weekly', metric: 'top_apps', detail: '按去重活跃设备数排名',
    question: ' Top 5 应用有哪些？' },
  { table: 'app_weekly', metric: 'apr', detail: '查看崩溃或无响应的影响',
    question: ' APR 稳定性如何？按版本统计' },
] as const;

export const analysisPeriods = ['上周', '近7天', '近30天'] as const;
export type AnalysisPeriod = typeof analysisPeriods[number];

// Match GenieQueryPlanner's binding rules for suggestions. Access is still checked on each ask.
export function resolvedTables(space: Pick<GenieSpaceItem, 'tables' | 'catalog' | 'schema'>) {
  const bound = new Set<string>();
  const identifier = /^[a-z_][a-z0-9_]{0,127}$/;
  for (const raw of space.tables ?? []) {
    const parts = raw.trim().toLowerCase().split('.');
    if (parts.length > 3) continue;
    const catalog = parts.length === 3 ? parts[0] : (space.catalog ?? '').trim().toLowerCase();
    const schema = parts.at(-2) ?? (space.schema ?? '').trim().toLowerCase();
    const table = parts.at(-1) ?? '';
    if ((catalog || parts.length === 3) && !identifier.test(catalog)) continue;
    if (!identifier.test(schema) || !identifier.test(table)) continue;
    bound.add([catalog, schema, table].filter(Boolean).join('.'));
  }
  return [...bound];
}

export function metricCards(tables: string[], period: AnalysisPeriod = '上周') {
  const bound = new Set(tables.map(table => table.trim().toLowerCase()));
  const names = [...bound].map(table => table.split('.').at(-1));
  return suggestions
    .filter(({ table }) => names.includes(table) && names.indexOf(table) === names.lastIndexOf(table))
    .map(({ metric, question, detail }) => ({
      metric, title: metricLabels[metric], detail, question: period + question,
    }));
}

export function starterCards(tables: string[], questions: string[]): Starter[] {
  const cards = new Map<string, Starter>();
  for (const raw of questions) {
    const question = raw.trim();
    if (question) cards.set(question, { question });
  }
  for (const card of metricCards(tables)) cards.set(card.question, card);
  if (!cards.size) {
    return tables.slice(0, 3).map((table) => ({ question: `统计 ${table} 表总行数` }));
  }
  return [...cards.values()].slice(0, 6);
}

export function starterQuestions(tables: string[], questions: string[]) {
  return starterCards(tables, questions).map((card) => card.question);
}

export function followUps(context: GenieContext) {
  const { metric, groupBy = [] } = context;
  const options: string[] = [];
  if (metric === 'fingerprint_rate' && !groupBy.includes('os_build')) options.push('按版本呢？');
  if ((metric === 'activations' || metric === 'fingerprint_rate') && !groupBy.includes('dt')) options.push('按天呢？');
  if (metric === 'apr' && !groupBy.includes('app')) options.push('按应用呢？');
  if (groupBy.length && metric && metric !== 'top_apps' && metric !== 'count') options.push('整体呢？');
  if (metric === 'top_apps') options.push('同一时间段的 APR 呢？');
  return options;
}
