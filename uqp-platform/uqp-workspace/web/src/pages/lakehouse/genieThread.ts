import type { GenieMessageItem, GenieContext, GenieSpaceItem } from '../../api/lakehouse/analytics';

export const metricLabels = {
  count: '记录数',
} satisfies Record<NonNullable<GenieContext['metric']>, string>;

export const dimensionLabel = (name: string) => name;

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
  if (response.spaceId !== spaceId) throw new Error('问数结果来自其他问数空间，已忽略');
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
  const { table, metric, dateColumn, from, to, groupBy } = context;
  const days = from && to && from !== to ? `${from} 至 ${to}` : from || to;
  return [
    metric ? metricLabels[metric] : '',
    days ? (dateColumn ? `${dateColumn} ${days}` : days) : '',
    groupBy?.map(dimensionLabel).join('、'),
    table,
  ].filter((s): s is string => Boolean(s));
}

export type Starter = { question: string; title?: string; detail?: string };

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

export function starterCards(tables: string[], questions: string[]): Starter[] {
  const cards = new Map<string, Starter>();
  for (const raw of questions) {
    const question = raw.trim();
    if (question) cards.set(question, { question });
  }
  if (!cards.size) {
    return tables.slice(0, 4).map((table) => ({ question: `统计 ${table} 表总行数` }));
  }
  return [...cards.values()].slice(0, 6);
}

export function starterQuestions(tables: string[], questions: string[]) {
  return starterCards(tables, questions).map((card) => card.question);
}

export function followUps(context: GenieContext) {
  const { metric, groupBy = [], from } = context;
  const options: string[] = [];
  if (metric === 'count') {
    if (groupBy.length) options.push('整体呢？');
    if (!from) options.push('近 7 天呢？');
    else options.push('上周呢？');
  }
  return options;
}
