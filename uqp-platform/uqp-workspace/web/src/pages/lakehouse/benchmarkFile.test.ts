import { afterEach, describe, expect, it, vi } from 'vitest';
import type { GenieContext } from '../../api/lakehouse/analytics';
import { parseBenchmarkFile, serializeBenchmarkFile } from './benchmarkFile';
import { caseId, type BenchmarkSuite } from './genieBenchmark';

const scope = 'd'.repeat(64);
const dates = { from: '2026-12-07', to: '2026-12-13' };
const table = 'datalake.terminal_ops.app_weekly';
const expected: GenieContext = { metric: 'apr', table, groupBy: ['os_build', 'app'], ...dates };

async function fixture(): Promise<BenchmarkSuite> {
  const questions: Pick<BenchmarkSuite['cases'][number], 'question' | 'context' | 'expected'>[] = [
    { question: '按应用呢？', context: { table, metric: 'apr', groupBy: ['os_build'], ...dates }, expected },
    { question: '总行数', context: {}, expected: { table: 'terminal_ops.device_activation', metric: 'count' } },
    { question: '上周 OPPO 新品激活量', expected: {
      table: 'terminal_ops.device_activation', metric: 'activations', brand: 'oppo', groupBy: ['model'], ...dates,
    } },
    { question: '上周 TOP 应用', expected: { table, metric: 'top_apps', groupBy: ['app'], ...dates } },
    { question: '昨天', context: { metric: 'fingerprint_rate' }, expected: {
      table: 'datalake.terminal_ops.fold_fingerprint', metric: 'fingerprint_rate', groupBy: [], ...dates,
    } },
  ];
  const cases = await Promise.all(questions.map(async (item) => ({
    ...item, id: await caseId(item.question, item.context), sqlHash: 'a'.repeat(64), resultHash: 'c'.repeat(64),
  })));
  return { version: 1, scope, cases, history: [{
    label: '维测周报', at: '2026-12-13T00:00:00.000Z', results: [{ id: cases[0].id, status: 'MATCH', durationMs: 0 }],
  }] };
}

const parse = (value: unknown) => parseBenchmarkFile(JSON.stringify(value), scope);
afterEach(() => vi.unstubAllGlobals());

describe('个人问数评测文件', () => {
  it('无请求往返保存五个指标、部分题目历史和缺省或待澄清的上下文', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const suite = await fixture();
    expect(await parseBenchmarkFile(serializeBenchmarkFile(suite), scope)).toEqual(suite);
    await expect(parse({ ...suite, history: [] })).resolves.toMatchObject({ history: [] });
    expect(fetch).not.toHaveBeenCalled();
  });

  it('白名单导出各层字段，严格拒绝包含额外字段的外来文件', async () => {
    const suite = await fixture();
    const entry = suite.cases[0];
    const run = suite.history[0];
    const result = run.results[0];
    const dirty = [
      { ...suite, accessToken: 'secret' },
      { ...suite, cases: [{ ...entry, generatedSql: 'SELECT secret' }] },
      { ...suite, cases: [{ ...entry, context: { ...entry.context, sql: 'SELECT secret' } }] },
      { ...suite, cases: [{ ...entry, expected: { ...expected, answerText: 'secret' } }] },
      { ...suite, history: [{ ...run, rows: [['secret']] }] },
      { ...suite, history: [{ ...run, results: [{ ...result, columns: ['secret'] }] }] },
    ];
    for (const file of dirty) {
      await expect(parse(file)).rejects.toThrow('字段');
      const exported = serializeBenchmarkFile(file);
      expect(exported).not.toContain('secret');
      await expect(parseBenchmarkFile(exported, scope)).resolves.toMatchObject({ scope });
    }
  });

  it('按 UTF-8 字节限制大小，校验专家与题目身份并拒绝重复题目', async () => {
    const suite = await fixture();
    const entry = suite.cases[0];
    const raw = serializeBenchmarkFile(suite);
    await expect(parseBenchmarkFile('{"label":"' + '字'.repeat(350000) + '"}', scope)).rejects.toThrow('1 MiB');
    await expect(parseBenchmarkFile(raw, 'a'.repeat(64))).rejects.toThrow('账号');
    await expect(parseBenchmarkFile('{', scope)).rejects.toThrow('JSON');
    await expect(parse({ ...suite, version: 2 })).rejects.toThrow('版本');
    await expect(parse({ ...suite, cases: [] })).rejects.toThrow();
    await expect(parse({ ...suite, cases: Array(21).fill(entry) })).rejects.toThrow('20');
    await expect(parse({ ...suite, history: Array(21).fill(suite.history[0]) })).rejects.toThrow('20');
    await expect(parse({ ...suite, cases: [entry, entry] })).rejects.toThrow('重复');
    for (const patch of [
      { id: 'A'.repeat(64) }, { id: 'e'.repeat(64) }, { question: '昨天呢？' }, { context: {} },
      { resultHash: '' }, { sqlHash: 'b'.repeat(65) }, { question: '   ' }, { question: '一'.repeat(2001) },
    ]) {
      await expect(parse({ ...suite, cases: [{ ...entry, ...patch }], history: [] })).rejects.toThrow();
    }
  });

  it('拒绝题目或标签中的 SQL 和控制字符，生成匹配的题目标识也不会放行', async () => {
    const suite = await fixture();
    for (const text of ['请执行 SELECT * FROM t', 'DROP TABLE t', 'ＵＰＤＡＴＥ t SET n=1', '问\u0000题']) {
      const entry = { ...suite.cases[0], question: text, id: await caseId(text, suite.cases[0].context) };
      const value = { ...suite, cases: [entry], history: [] };
      await expect(parse(value)).rejects.toThrow('普通文本');
      expect(() => serializeBenchmarkFile(value)).toThrow('普通文本');
      await expect(parse({ ...suite, history: [{ ...suite.history[0], label: text }] })).rejects.toThrow('普通文本');
    }
  });

  it('拒绝不支持的口径、日期、表和分组', async () => {
    const suite = await fixture();
    const entry = suite.cases[0];
    for (const target of [
      {}, { table }, { ...expected, metric: 'other' }, { ...expected, table: 'app_weekly' },
      { ...expected, table: 'datalake.terminal_ops.device_activation' }, { ...expected, table: 'ops.app_weekly;--' },
      { ...expected, brand: 'oppo' }, { ...expected, groupBy: ['app', 'app'] }, { ...expected, groupBy: ['dt'] },
      { ...expected, groupBy: ['device_key'] }, { ...expected, metric: 'top_apps', groupBy: [] },
      { ...expected, metric: 'count', groupBy: ['model'] }, { ...expected, metric: 'fingerprint_rate' },
      { ...expected, from: '2026-12-14' }, { ...expected, from: '2026-02-29' },
      { ...expected, from: undefined }, { ...expected, from: undefined, to: undefined },
    ]) {
      await expect(parse({ ...suite, cases: [{ ...entry, expected: target }] })).rejects.toThrow();
    }
    await expect(parse({ ...suite, cases: [{ ...entry, context: null }] })).rejects.toThrow();
  });

  it('只接受当前题目的单条结论及有效的时间、标签与耗时', async () => {
    const suite = await fixture();
    const run = suite.history[0];
    const result = run.results[0];
    for (const patch of [
      { at: '2026-02-30T00:00:00Z' }, { at: 'invalid' }, { label: ' ' }, { label: '一'.repeat(49) },
      { results: [] }, { results: [result, result] }, { results: [{ ...result, id: 'e'.repeat(64) }] },
      { results: [{ ...result, status: 'OK' }] }, { results: [{ ...result, durationMs: -1 }] },
      { results: [{ ...result, durationMs: 0.1 }] }, { results: [{ ...result, durationMs: '0' }] },
    ]) {
      await expect(parse({ ...suite, history: [{ ...run, ...patch }] })).rejects.toThrow();
    }
  });
});
