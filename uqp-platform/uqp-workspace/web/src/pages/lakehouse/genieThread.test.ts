import { describe, expect, it } from 'vitest';
import type { GenieMessageItem, GenieContext } from '../../api/lakehouse/analytics';
import { completeTurn, contextTags, followUps, metricCards, resolvedTables, starterCards, starterQuestions, type Thread } from './genieThread';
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
  it('只采用本轮、当前专家的回答', () => {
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
  it('时间选择只生成受控的指标提问，不改写预设问题或附加泛化行数查询', () => {
    const tables = ['datalake.terminal_ops.APP_WEEKLY', 'datalake.terminal_ops.device_activation'];
    expect(metricCards(tables, '近7天').map(card => card.question)).toEqual([
      '近7天 OPPO 最新上市产品的激活量，按机型统计',
      '近7天 Top 5 应用有哪些？',
      '近7天 APR 稳定性如何？按版本统计',
    ]);
    expect(metricCards([base.table!], '近30天')).toMatchObject([
      { metric: 'fingerprint_rate', question: '近30天折叠屏指纹解锁率，按机型和版本统计' },
    ]);
    expect(metricCards(['datalake.terminal_ops.app_weekly_old'])).toEqual([]);
    expect(starterCards(tables, ['昨天的记录数'])[0].question).toBe('昨天的记录数');
  });
  it('按专家的配置补齐表名，排除缺少默认库的裸表和跨库同名的歧义指标', () => {
    const scope = { catalog: 'datalake', schema: 'terminal_ops' };
    const tables = resolvedTables({ ...scope, tables: [
      'APP_WEEKLY', 'terminal_ops.app_weekly', 'datalake.terminal_ops.app_weekly', 'raw..bad', '.ops.bad',
      'raw.extra.ops.bad', 'invalid-name', '   ',
    ] });
    expect(tables).toEqual(['datalake.terminal_ops.app_weekly']);
    expect(metricCards(tables)).toHaveLength(2);
    expect(metricCards([...tables, 'archive.terminal_ops.app_weekly'])).toEqual([]);
    expect(resolvedTables({ catalog: '', schema: '', tables: ['fold_fingerprint', 'ops.device_activation'] }))
      .toEqual(['ops.device_activation']);
  });
  it('按实际绑定表推荐四种指标，保留专家预设问题且不重复', () => {
    const tables = [base.table!, 'datalake.terminal_ops.device_activation', 'terminal_ops.APP_WEEKLY'];
    const cards = starterCards(tables, [' 先看总行数 ', '先看总行数', '']);
    expect(cards).toHaveLength(5);
    expect(cards[0].question).toBe('先看总行数');
    for (const text of ['OPPO', '指纹解锁率', 'Top 5', 'APR']) {
      expect(cards.some(({ title, question }) => title && question.includes(text))).toBe(true);
    }
    expect(starterQuestions(['app_weekly'], [])).toHaveLength(2);
    expect(starterQuestions(['device_activation_history'], []).join(' ')).not.toContain('激活量');
  });
  it('保留 OPPO 品牌条件，在切换至周表指标后显示周结束日并重置分组', () => {
    const activation: GenieContext = { ...base, metric: 'activations', table: 'device_activation', brand: 'oppo' };
    const done = completeTurn(started, 1, 'a', reply('SUCCEEDED', activation));
    expect(contextTags(done.confirmed)).toContain('OPPO');
    expect(followUps(activation)).toContain('按天呢？');
    const weekly: GenieContext = {
      table: 'app_weekly', metric: 'top_apps', groupBy: ['app'], from: '2026-12-07', to: '2026-12-13',
    };
    const updated = completeTurn({ ...done, turns: [...done.turns, { id: 2, question }] }, 2, 'a', reply('SUCCEEDED', weekly));
    expect(contextTags(updated.confirmed)).toEqual(['应用活跃设备数 Top 5', '周结束日 2026-12-07 至 2026-12-13', '应用', 'app_weekly']);
    expect(followUps(weekly)).toEqual(['同一时间段的 APR 呢？']);
    expect(followUps({ ...weekly, metric: 'apr', groupBy: ['os_build'] })).toContain('按应用呢？');
    expect(followUps({ ...weekly, metric: 'apr', groupBy: ['os_build', 'app'] })).not.toContain('按应用呢？');
  });
});
