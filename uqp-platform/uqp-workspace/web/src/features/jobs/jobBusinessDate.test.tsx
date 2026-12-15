import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { JobBusinessDateFields } from './JobBusinessDateFields';
import {
  businessDateError, dateEnabled, dateLiteral, defaultDateOffset, previewBusinessDate, setBusinessDate, shiftBusinessDate,
} from './jobBusinessDate';
import { jobDraft, newTask, saveJobDraft } from './jobDraft';
import { linkSequentialTasks, renameTaskKey } from './jobGraph';

const ds = { cid: '42', engine: 'TRINO', catalog: 'datalake' };
const draft = { ...jobDraft(null, ds), name: '指纹识别日报' };
const daily = {
  ...newTask(ds, 1),
  sql: `SELECT model FROM datalake.terminal_ops.fold_fingerprint WHERE dt = ${dateLiteral}`,
};
const dated = { ...daily, businessDateOffsetDays: -1 };
afterEach(() => {
  vi.unstubAllGlobals();
});

describe('作业业务日期', () => {
  it('旧作业不按 SQL 自动推断参数，关闭时不改动 SQL', () => {
    expect(dateEnabled([daily])).toBe(false);
    expect(businessDateError([{ sql: "SELECT '${business_date}'" }])).toBeNull();
    expect(setBusinessDate([dated], undefined)).toEqual([daily]);
    expect(setBusinessDate([daily], defaultDateOffset)).toEqual([dated]);
  });

  it.each([-31, -1, 0])('新增节点和图改名后仍将整单的偏移 %d 天与原始 SQL 一并提交', async (offset) => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'task1' }));
    vi.stubGlobal('fetch', fetch);
    const current = setBusinessDate([daily], offset);
    const next = newTask(ds, 2, current[0].businessDateOffsetDays);
    const tasks = renameTaskKey(linkSequentialTasks([...current, next]), 0, 'clean');
    await saveJobDraft(undefined, { ...draft, tasks });
    expect(JSON.parse(fetch.mock.calls[0][1].body).tasks).toEqual([
      { ...daily, taskKey: 'clean', dependsOn: [], businessDateOffsetDays: offset },
      { ...newTask(ds, 2), taskKey: 'task_2', dependsOn: ['clean'], businessDateOffsetDays: offset },
    ]);
  });

  it.each([
    { tasks: [dated, daily] },
    { tasks: [daily, dated] },
    { tasks: [dated, { ...dated, businessDateOffsetDays: 0 }] },
    { tasks: [{ ...dated, businessDateOffsetDays: 1 }] },
    { tasks: [{ ...dated, businessDateOffsetDays: -32 }] },
    { tasks: [{ ...dated, businessDateOffsetDays: -1.5 }] },
    { tasks: [{ ...dated, queryId: 'q1' }] },
    { tasks: [dated, { ...dated, queryId: 'q1', sql: '' }] },
    { tasks: [newTask(ds, 2, -1)] },
  ])('参数冲突或使用保存查询时不发送保存请求 %j', async ({ tasks }) => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    await expect(saveJobDraft('j1', { ...draft, tasks })).rejects.toThrow();
    expect(fetch).not.toHaveBeenCalled();
  });

  it('允许 DATE 变体与多个字面量，其他 SQL 不必使用参数', () => {
    const sql = "SELECT date\t'${business_date}', /* test */ DaTe\n'${business_date}'";
    expect(businessDateError([newTask(ds, 2, -1), { ...dated, sql }])).toBeNull();
  });

  it.each([
    "SELECT '${business_date}'", "SELECT DATE '${BUSINESS_DATE}'", "SELECT DATE '${business_date}'x",
    "SELECT other.DATE '${business_date}'", "SELECT DATE '${other}'", 'SELECT {{ ds }}',
    `SELECT 1 -- ${dateLiteral}`, `SELECT /* ${dateLiteral} */ 1`, `SELECT "${dateLiteral}"`, `SELECT $$${dateLiteral}$$`,
  ])('拒绝错误位置的参数或其他模板 %s', (sql) => {
    expect(businessDateError([dated, { ...dated, sql }])).toContain('第 2 个节点');
  });

  it('按作业本地自然日计算，覆盖夏令时切换、跨年、闰日和无效时区', () => {
    const now = new Date('2026-03-09T04:10:00Z');
    expect(previewBusinessDate('America/New_York', -1, now)).toBe('2026-03-08');
    expect(previewBusinessDate('America/Los_Angeles', -1, now)).toBe('2026-03-07');
    expect(previewBusinessDate('Invalid/Zone', -1, now)).toBe('');
    expect(shiftBusinessDate('2026-01-01', -31)).toBe('2025-12-01');
    expect(shiftBusinessDate('2024-03-01', -1)).toBe('2024-02-29');
    expect(shiftBusinessDate('2025-02-29', 0)).toBe('');
    expect(shiftBusinessDate('1900-01-01', -1)).toBe('');
  });

  it('展示整单设置、试算、复制入口，绑定查询时禁用', () => {
    const draw = (tasks: typeof daily[]) => renderToStaticMarkup(
      <JobBusinessDateFields tasks={tasks} timezone="Asia/Shanghai" disabled={false} error={null} onChange={vi.fn()} />,
    );
    const html = draw([dated]);
    for (const text of ['试算区间结束日', 'Asia/Shanghai', '偏移 -1 天', '复制日期字面量', '${business_date}']) {
      expect(html).toContain(text);
    }
    expect(draw([daily])).toContain('原样保留');
    expect(draw([{ ...daily, queryId: 'q1' }])).toContain('aria-disabled="true"');
  });
});
