import { describe, expect, it } from 'vitest';
import type { GenieMessageItem, GenieContext } from '../../api/lakehouse/analytics';
import { completeTurn, contextTags, starterQuestions, type Thread } from './genieThread';
const base: GenieContext = {
  metric: 'fingerprint_rate',
  groupBy: ['model'],
  table: 'datalake.terminal_ops.fold_fingerprint',
  from: '2026-12-12',
  to: '2026-12-12',
};
const question = '按版本呢？';
const started: Thread = { confirmed: base, turns: [{ id: 1, question, context: base }] };
const reply = (status: string, context: GenieContext) =>
  ({ spaceId: 'a', question, status, analysis: { context } }) as GenieMessageItem;

describe('问数对话上下文', () => {
  it('只采用本轮、当前空间的回答', () => {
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
  it('追问确认后展示准确维度与日期', () => {
    const next = { ...base, groupBy: ['model', 'os_build'] };
    const done = completeTurn(started, 1, 'a', reply('SUCCEEDED', next));
    expect(contextTags(done.confirmed)).toEqual(['指纹解锁率', '2026-12-12', '机型、系统版本', base.table]);
    expect(contextTags(undefined)).toEqual([]);
  });
  it('仅在业务表匹配时提供指纹率问题', () => {
    expect(starterQuestions([base.table!], [])[0]).toContain('指纹解锁率');
    expect(starterQuestions(['datalake.ops.events'], [])[0]).not.toContain('指纹');
    expect(starterQuestions([], ['问题', '问题'])).toEqual(['问题']);
  });
});
