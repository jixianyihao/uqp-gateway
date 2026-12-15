import { describe, expect, it } from 'vitest';
import type { GenieMessageItem, GenieContext } from '../../api/lakehouse/analytics';
import { completeTurn, contextTags, followUps, resolvedTables, starterCards, starterQuestions, type Thread } from './genieThread';

const base: GenieContext = {
  metric: 'count',
  groupBy: ['region'],
  table: 'lakehouse.sales.orders',
  from: '2026-12-12',
  to: '2026-12-12',
};
const question = '再按 channel 呢？';
const started: Thread = { confirmed: base, turns: [{ id: 1, question, context: base }] };
const reply = (status: string, context: GenieContext) =>
  ({ spaceId: 'a', question, status, analysis: { context } }) as GenieMessageItem;

describe('问数对话上下文', () => {
  it('只采用本轮、当前问数空间的回答', () => {
    const r = reply('SUCCEEDED', base);
    expect(completeTurn(started, 2, 'a', r)).toBe(started);
    expect(() => completeTurn(started, 1, 'b', r)).toThrow();
    const done = completeTurn(started, 1, 'a', r);
    expect(completeTurn(done, 1, 'a', r)).toBe(done);
  });

  it('澄清与成功口径独立，失败不覆盖已确认口径', () => {
    const partial = { table: base.table };
    const t = completeTurn(started, 1, 'a', reply('NEEDS_CLARIFICATION', partial));
    expect(t.clarification).toEqual(partial);
    expect(t.confirmed).toEqual(base);
    const failed = completeTurn({ ...t, turns: [...t.turns, { id: 2, question }] }, 2, 'a', reply('FAILED', {}));
    expect(failed.confirmed).toEqual(base);
    expect(failed.clarification).toBeUndefined();
  });

  it('追问确认后展示准确维度、日期列与日期', () => {
    const next: GenieContext = { ...base, dateColumn: 'order_date', groupBy: ['region', 'channel'] };
    const done = completeTurn(started, 1, 'a', reply('SUCCEEDED', next));
    expect(contextTags(done.confirmed)).toEqual(['记录数', 'order_date 2026-12-12', 'region、channel', base.table]);
    expect(contextTags(undefined)).toEqual([]);
  });

  it('按问数空间配置补齐表名并生成通用起始问题', () => {
    const scope = { catalog: 'lakehouse', schema: 'sales' };
    const tables = resolvedTables({ ...scope, tables: [
      'ORDERS', 'sales.orders', 'lakehouse.sales.orders', 'raw..bad', '.sales.bad',
      'raw.extra.sales.bad', 'invalid-name', '   ',
    ] });
    expect(tables).toEqual(['lakehouse.sales.orders']);
    expect(resolvedTables({ catalog: '', schema: '', tables: ['orders', 'sales.daily_revenue'] }))
      .toEqual(['sales.daily_revenue']);
    expect(starterQuestions(tables, [])).toEqual(['统计 lakehouse.sales.orders 表总行数']);
    expect(starterCards(tables, [' 昨天的订单数 ', '昨天的订单数', '']).map(c => c.question)).toEqual(['昨天的订单数']);
  });

  it('根据当前聚合上下文提供通用追问建议', () => {
    expect(followUps(base)).toEqual(['整体呢？', '上周呢？']);
    expect(followUps({ metric: 'count', table: base.table })).toEqual(['近 7 天呢？']);
  });
});
