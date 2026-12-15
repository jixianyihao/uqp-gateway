import { describe, expect, it } from 'vitest';
import type { GenieContext, GenieMessageItem } from '../../api/lakehouse/analytics';
import { captureBaseline, caseId, compareAnswer, hashText } from './genieBenchmark';

const period = { from: '2026-12-07', to: '2026-12-13' };
const weekly = 'datalake.terminal_ops.app_weekly';
const fingerprint = 'datalake.terminal_ops.fold_fingerprint';
const activation = 'datalake.terminal_ops.device_activation';
const days = "BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'";
const question = '上周按版本看 APR 稳定性';
const aprFormula = 'ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / NULLIF(COUNT(DISTINCT device_key), 0), 2)';

function receipt(
  context: GenieContext, formula: string, valueColumn: string, generatedSql: string, rows: unknown[][],
): GenieMessageItem {
  const type = ['pct', 'affected_pct'].includes(valueColumn) ? 'double' : 'bigint';
  return {
    id: 'message-1', spaceId: 'space-a', account: 'actor', durationMs: 18, createdAt: '2026-12-14',
    question, answerText: '原始回答不保存', engineMode: 'SCHEMA_ENGINE', status: 'SUCCEEDED', generatedSql,
    analysis: { context, formula, valueColumn, queryId: 'private-query-id' },
    result: {
      columns: [...(context.groupBy ?? []).map(name => ({ name, type: 'string' })), { name: valueColumn, type }],
      rows, rowCount: rows.length, truncated: false,
    },
  };
}

function apr() {
  return receipt({ ...period, metric: 'apr', table: weekly, groupBy: ['os_build'] }, aprFormula, 'affected_pct',
    `SELECT os_build, ${aprFormula} AS affected_pct\nFROM ${weekly}\nWHERE week_end ${days}\nGROUP BY os_build\nORDER BY os_build LIMIT 100`,
    [['B.31', '0.1250'], ['B.32', null]]);
}

function top() {
  return receipt({ ...period, metric: 'top_apps', table: weekly, groupBy: ['app'] }, 'COUNT(DISTINCT device_key)', 'active',
    `SELECT app, COUNT(DISTINCT device_key) AS active FROM ${weekly} WHERE week_end ${days} GROUP BY app ORDER BY active DESC, app LIMIT 5`,
    [['相机', 9632], ['相册', 9180]]);
}

const capture = (message: GenieMessageItem) => captureBaseline(question, undefined, message);

describe('Workspace aggregate benchmark', () => {
  it('uses stable SHA-256 identifiers and separates the supplied context from the resolved one', async () => {
    expect(await hashText('abc')).toBe('ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
    expect(await caseId(question)).toBe(await caseId(question, {}));
    const context: GenieContext = { metric: 'count', table: weekly, groupBy: ['app'] };
    const message = apr();
    const entry = await captureBaseline(question, context, message);
    expect(entry.id).toBe(await caseId(question, { table: weekly, groupBy: ['app'], metric: 'count' }));
    expect(entry.id).not.toBe(await caseId(question));
    expect(entry.id).not.toBe(await caseId(question + '？', context));
    for (const hash of [entry.id, entry.sqlHash, entry.resultHash]) expect(hash).toMatch(/^[a-f0-9]{64}$/);
    context.groupBy!.push('os_build');
    message.analysis!.context.groupBy!.push('app');
    expect(entry.context?.groupBy).toEqual(['app']);
    expect(entry.expected.groupBy).toEqual(['os_build']);
    const json = JSON.stringify(entry);
    for (const raw of ['SELECT', 'device_key', '原始回答', 'B.31', '0.1250', 'actor', 'private-query-id']) {
      expect(json).not.toContain(raw);
    }
  });

  it('ignores ordinary group order, response metadata, decimal padding and SQL layout', async () => {
    const entry = await capture(apr());
    const next = apr();
    next.generatedSql = next.generatedSql.replaceAll('\n', '\t  ');
    next.result!.rows = [['B.32', null], ['B.31', 0.125]];
    next.durationMs = 231;
    next.analysis!.queryId = 'new';
    next.id = 'message-2';
    expect(await compareAnswer(entry, next)).toEqual({ id: entry.id, status: 'MATCH', durationMs: 231 });
    next.result!.rows[1][1] = '0.125000000000000001';
    expect((await compareAnswer(entry, next)).status).toBe('DATA_CHANGED');
    expect((await capture(next)).sqlHash).toBe(entry.sqlHash);
  });

  it('preserves Top 5 order and rejects an overlong ranking', async () => {
    const next = top();
    const entry = await capture(next);
    next.result!.rows.reverse();
    expect((await compareAnswer(entry, next)).status).toBe('DATA_CHANGED');
    next.result!.rows = Array.from({ length: 6 }, (_, i) => [String(i), 10 - i]);
    next.result!.rowCount = 6;
    await expect(capture(next)).rejects.toThrow();
  });

  it('separates changed SQL or a resolved date window from a data refresh', async () => {
    const entry = await capture(apr());
    const next = apr();
    next.analysis!.context.from = '2026-12-06';
    next.generatedSql = next.generatedSql.replace(period.from, '2026-12-06');
    expect((await compareAnswer(entry, next)).status).toBe('LOGIC_CHANGED');
    expect((await capture(next)).resultHash).toBe(entry.resultHash);
    expect((await compareAnswer({ ...entry, sqlHash: await hashText('old') }, apr())).status).toBe('LOGIC_CHANGED');
    expect((await compareAnswer(entry, top())).status).toBe('LOGIC_CHANGED');
  });

  it('keeps spaces in the brand literal and verifies both scopes of the latest batch', async () => {
    const message = receipt({ ...period, table: activation, metric: 'activations', brand: 'oppo', groupBy: ['model'] },
      'COUNT(DISTINCT device_key)', 'activated',
      `SELECT model, COUNT(DISTINCT device_key) AS activated FROM ${activation} ` +
      `WHERE launch_date = (SELECT MAX(launch_date) FROM ${activation} WHERE LOWER(model) LIKE 'oppo %') ` +
      `AND LOWER(model) LIKE 'oppo %' AND dt ${days} GROUP BY model ORDER BY activated DESC, model LIMIT 100`,
      [['OPPO Find X10', 34820]]);
    expect((await capture(message)).expected.brand).toBe('oppo');
    for (const sql of [
      message.generatedSql.replace("'oppo %'", "'oppo  %'"),
      message.generatedSql.replace(" WHERE LOWER(model) LIKE 'oppo %'", ''),
      message.generatedSql.replace(activation, weekly),
    ]) await expect(capture({ ...message, generatedSql: sql })).rejects.toThrow();
  });

  it('accepts the legacy aggregate contracts and refuses unsafe counts', async () => {
    const rate = 'SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)';
    const message = receipt({ ...period, metric: 'fingerprint_rate', table: fingerprint }, rate, 'pct',
      `SELECT ${rate} AS pct FROM ${fingerprint} WHERE dt ${days}`, [[97.45]]);
    expect((await capture(message)).expected.metric).toBe('fingerprint_rate');
    const count = receipt({ table: fingerprint, metric: 'count', groupBy: [] }, 'COUNT(*)', 'total_rows',
      `SELECT COUNT(*) AS total_rows FROM ${fingerprint}`, [[0]]);
    const baseline = await capture(count);
    for (const value of [null, true, -1, 1.5, '1.5', Number.MAX_SAFE_INTEGER + 1, '9007199254740993', {}, ['1']]) {
      count.result!.rows = [[value]];
      expect((await compareAnswer(baseline, count)).status).toBe('UNAVAILABLE');
    }
  });

  it('does not count unclear, failed or incomplete receipts as drift', async () => {
    const message = apr();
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
    const message = apr();
    const result = message.result!;
    const analysis = message.analysis!;
    for (const invalid of [
      { question: '另一个问题' }, { engineMode: 'LLM_GATEWAY' }, { analysis: undefined }, { result: null },
      { generatedSql: `SELECT device_key FROM ${weekly}` }, { generatedSql: message.generatedSql + ' UNION SELECT 1, 2' },
      { analysis: { ...analysis, valueColumn: 'active' } }, { analysis: { ...analysis, formula: 'COUNT(*)' } },
      { analysis: { ...analysis, context: { ...analysis.context, from: '2026-02-31' } } },
      { analysis: { ...analysis, context: { ...analysis.context, groupBy: ['device_key'] } } },
      { result: { ...result, columns: [...result.columns, { name: 'device_key', type: 'string' }] } },
      { result: { ...result, rowCount: 1 } },
      ...[NaN, Infinity, 101, {}, ['x']].map(value => ({ result: { ...result, rows: [['x', value], ['y', null]] } })),
    ]) await expect(capture({ ...message, ...invalid })).rejects.toThrow();
  });
});
