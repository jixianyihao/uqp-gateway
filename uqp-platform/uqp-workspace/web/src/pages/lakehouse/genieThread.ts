import type { GenieMessageItem, GenieContext } from '../../api/lakehouse/analytics';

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
  const labels: Record<string, string> = { model: '机型', os_build: '系统版本', dt: '日期' };
  if (!context) return [];
  const { table, metric, from, to, groupBy } = context;
  return [
    metric === 'fingerprint_rate' ? '指纹解锁率' : metric === 'count' ? '记录数' : '',
    from && to && from !== to ? `${from} 至 ${to}` : from || to,
    groupBy?.map((col) => labels[col] || col).join('、'),
    table,
  ].filter((s): s is string => Boolean(s));
}

export function starterQuestions(tables: string[], questions: string[]) {
  if (questions.length) return [...new Set(questions)].slice(0, 6);
  if (tables.some((t) => t.split('.').at(-1) === 'fold_fingerprint')) {
    return ['昨天折叠屏指纹解锁率是多少？', '昨天按机型和版本统计指纹解锁率'];
  }
  return tables.slice(0, 3).map((table) => `统计 ${table} 表总行数`);
}
