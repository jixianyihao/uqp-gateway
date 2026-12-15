import { describe, expect, it } from 'vitest';
import type { GenieContext, GenieMessageItem } from '../../api/lakehouse/analytics';
import { captureBaseline, caseId, compareAnswer, hashText } from './genieBenchmark';

const period = { from: '2026-12-07', to: '2026-12-13' };
const orders = 'lakehouse.sales.orders';
const revenue = 'lakehouse.sales.daily_revenue';
const days = "BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'";
const question = '上周按 region 统计 orders 总行数';

function receipt(context: GenieContext, generatedSql: string, rows: unknown[][]): GenieMessageItem {
  return {
    id: 'message-1', spaceId: 'space-a', account: 'actor', durationMs: 18, createdAt: '2026-12-14',
    question, answerText: '原始回答不保存', engineMode: 'SCHEMA_ENGINE', status: 'SUCCEEDED', generatedSql,
    analysis: { context, formula: 'COUNT(*)', valueColumn: 'total_rows', queryId: 'private-query-id' },
    result: {
      columns: [...(context.groupBy ?? []).map(name => ({ name, type: 'varchar' })), { name: 'total_rows', type: 'bigint' }],
      rows, rowCount: rows.length, truncated: false,
    },
  };
}

function groupedCount() {
  return receipt({ ...period, metric: 'count', table: orders, groupBy: ['region'] },
    `SELECT region, COUNT(*) AS total_rows\nFROM ${orders}\nWHERE dt ${days}\nGROUP BY region\nORDER BY total_rows DESC, region LIMIT 100`,
    [['华东', 420], ['华南', 210]]);
}

const capture = (message: GenieMessageItem) => captureBaseline(question, undefined, message);

describe('Workspace aggregate benchmark', () => {
  it('uses stable SHA-256 identifiers and separates the supplied context from the resolved one', async () => {
    expect(await hashText('abc')).toBe('ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
    expect(await caseId(question)).toBe(await caseId(question, {}));
    const context: GenieContext = { metric: 'count', table: orders, groupBy: ['channel'] };
    const message = groupedCount();
    const entry = await captureBaseline(question, context, message);
    expect(entry.id).toBe(await caseId(question, { table: orders, groupBy: ['channel'], metric: 'count' }));
    expect(entry.id).not.toBe(await caseId(question));
    expect(entry.id).not.toBe(await caseId(question + '？', context));
    for (const hash of [entry.id, entry.sqlHash, entry.resultHash]) expect(hash).toMatch(/^[a-f0-9]{64}$/);
    context.groupBy!.push('region');
    message.analysis!.context.groupBy!.push('channel');
    expect(entry.context?.groupBy).toEqual(['channel']);
    expect(entry.expected.groupBy).toEqual(['region']);
    const json = JSON.stringify(entry);
    for (const raw of ['SELECT', '原始回答', '华东', '420', 'actor', 'private-query-id']) {
      expect(json).not.toContain(raw);
    }
  });

  it('ignores group row order, response metadata, and SQL layout', async () => {
    const entry = await capture(groupedCount());
    const next = groupedCount();
    next.generatedSql = next.generatedSql.replaceAll('\n', '\t  ');
    next.result!.rows = [['华南', 210], ['华东', '00420']];
    next.durationMs = 231;
    next.analysis!.queryId = 'new';
    next.id = 'message-2';
    expect(await compareAnswer(entry, next)).toEqual({ id: entry.id, status: 'MATCH', durationMs: 231 });
    next.result!.rows[1][1] = 421;
    expect((await compareAnswer(entry, next)).status).toBe('DATA_CHANGED');
    expect((await capture(next)).sqlHash).toBe(entry.sqlHash);
  });

  it('separates changed SQL or a resolved date window from a data refresh', async () => {
    const entry = await capture(groupedCount());
    const next = groupedCount();
    next.analysis!.context.from = '2026-12-06';
    next.generatedSql = next.generatedSql.replace(period.from, '2026-12-06');
    expect((await compareAnswer(entry, next)).status).toBe('LOGIC_CHANGED');
    expect((await capture(next)).resultHash).toBe(entry.resultHash);
    expect((await compareAnswer({ ...entry, sqlHash: await hashText('old') }, groupedCount())).status).toBe('LOGIC_CHANGED');
    const otherTable = receipt({ ...period, metric: 'count', table: revenue, groupBy: ['region'] },
      `SELECT region, COUNT(*) AS total_rows FROM ${revenue} WHERE dt ${days} GROUP BY region ORDER BY total_rows DESC, region LIMIT 100`,
      [['华东', 420], ['华南', 210]]);
    expect((await compareAnswer(entry, otherTable)).status).toBe('LOGIC_CHANGED');
  });

  it('supports custom dateColumn and refuses unsafe counts', async () => {
    const customDate = receipt({ ...period, metric: 'count', table: orders, dateColumn: 'order_date', groupBy: [] },
      `SELECT COUNT(*) AS total_rows FROM ${orders} WHERE order_date ${days}`, [[630]]);
    expect((await capture(customDate)).expected.dateColumn).toBe('order_date');

    const count = receipt({ table: orders, metric: 'count', groupBy: [] },
      `SELECT COUNT(*) AS total_rows FROM ${orders}`, [[0]]);
    const baseline = await capture(count);
    for (const value of [null, true, -1, 1.5, '1.5', Number.MAX_SAFE_INTEGER + 1, '9007199254740993', {}, ['1']]) {
      count.result!.rows = [[value]];
      expect((await compareAnswer(baseline, count)).status).toBe('UNAVAILABLE');
    }
  });

  it('does not count unclear, failed or incomplete receipts as drift', async () => {
    const message = groupedCount();
    const entry = await capture(message);
    for (const [status, expected] of [['NEEDS_CLARIFICATION', 'CLARIFY'], ['FAILED', 'UNAVAILABLE']]) {
      expect((await compareAnswer(entry, { ...message, status })).status).toBe(expected);
      await expect(capture({ ...message, status })).rejects.toThrow();
    }
    for (const change of [{ truncated: true }, { rowCount: 3 }]) {
      const incomplete = { ...message, result: { ...message.result!, ...change } };
      expect((await compareAnswer(entry, incomplete)).status).toBe('TRUNCATED');
      await expect(capture(incomplete)).rejects.toThrow();
    }
  });

  it('rejects malformed metrics, detail SQL, hidden columns and invalid rows', async () => {
    const message = groupedCount();
    const result = message.result!;
    const analysis = message.analysis!;
    for (const invalid of [
      { question: '另一个问题' }, { engineMode: 'LLM_GATEWAY' }, { analysis: undefined }, { result: null },
      { generatedSql: `SELECT region FROM ${orders}` }, { generatedSql: message.generatedSql + ' UNION SELECT 1, 2' },
      { analysis: { ...analysis, valueColumn: 'other_col' } }, { analysis: { ...analysis, formula: 'SUM(amount)' } },
      { analysis: { ...analysis, context: { ...analysis.context, from: '2026-02-31' } } },
      { analysis: { ...analysis, context: { ...analysis.context, groupBy: ['region; DROP TABLE x'] } } },
      { result: { ...result, columns: [...result.columns, { name: 'extra', type: 'varchar' }] } },
      { result: { ...result, rowCount: 1 } },
      ...[NaN, Infinity, -5, {}, ['x']].map(value => ({ result: { ...result, rows: [['华东', value], ['华南', 10]] } })),
    ]) await expect(capture({ ...message, ...invalid })).rejects.toThrow();
  });
});
